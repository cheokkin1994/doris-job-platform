package com.dorisjobs;

import com.dorisjobs.job.ManualRunService;
import com.dorisjobs.job.PlatformService;

import static com.dorisjobs.model.Models.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:manual_${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "spring.profiles.active=demo"})
@AutoConfigureMockMvc
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class ManualRunTest {
    @Autowired ManualRunService manual;
    @Autowired PlatformService platform;
    @Autowired PlatformStore store;
    @Autowired ObjectMapper mapper;
    @Autowired MockMvc mvc;
    @MockitoSpyBean DemoDorisGateway doris;
    Job job(){return store.jobs().stream().filter(j->j.version()>0).findFirst().orElseThrow();}
    ManualRunSubmit request(ManualRunPreview p){return new ManualRunSubmit(p.token(),true,UUID.randomUUID().toString());}
    Operation finished(String id,String status){
        await().atMost(Duration.ofSeconds(5)).untilAsserted(()->{
            Operation op=store.operation(id);assertThat(op.status()).isEqualTo(status);
            if(!status.equals("RUNNING"))assertThat(op.payload()).doesNotContainKey("sourcePaused");
        });return store.operation(id);
    }
    @Test void previewAndCancelDoNotWriteAndApiRequiresSecondConfirmation()throws Exception {
        Job job=job();clearInvocations(doris);
        var response=mvc.perform(post("/api/jobs/"+job.id()+"/run-preview").with(csrf())).andExpect(status().isOk()).andReturn().getResponse();
        var preview=mapper.readValue(response.getContentAsByteArray(),ManualRunPreview.class);
        assertThat(preview.sql()).startsWith("INSERT INTO `dws`.`daily_summary` WITH LABEL manual_").doesNotContain("CREATE JOB");
        mvc.perform(post("/api/jobs/"+job.id()+"/run").with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsBytes(new ManualRunSubmit(preview.token(),false,UUID.randomUUID().toString())))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/jobs/"+job.id()+"/run-preview")).andExpect(status().isForbidden());
        assertThatThrownBy(()->manual.submit(job.id(),request(preview),"another-user")).hasMessageContaining("预览无效");
        verify(doris,never()).write(anyString());verify(doris,never()).action(any(),anyString());verify(doris,never()).create(anyString(),anyString(),anyString());
    }
    @Test void confirmedRunWritesExactPreviewSqlAndKeepsVersionAndOriginalJob() {
        Job before=job();var preview=manual.preview(before.id(),"test");clearInvocations(doris);
        var op=manual.submit(before.id(),request(preview),"test");finished(op.id(),"SUCCEEDED");
        verify(doris,times(1)).write(preview.sql());verify(doris,never()).create(anyString(),anyString(),anyString());
        verify(doris).action(argThat(j->j.id().equals(before.nativeId())),eq("PAUSE"));verify(doris).action(argThat(j->j.id().equals(before.nativeId())),eq("RESUME"));
        Job after=store.job(before.id());assertThat(after.version()).isEqualTo(before.version());assertThat(after.nativeId()).isEqualTo(before.nativeId());assertThat(after.versions()).hasSize(before.versions().size());
        assertThat(store.operation(op.id()).type()).isEqualTo("MANUAL_RUN");assertThat(store.operation(op.id()).payload().get("sql")).isEqualTo(preview.sql());
    }
    @Test void pausedJobStaysPausedAndAnActiveTaskPreventsAnyWrite() {
        Job job=job();var nativeJob=doris.jobs().stream().filter(j->j.id().equals(job.nativeId())).findFirst().orElseThrow();doris.action(nativeJob,"PAUSE");
        var preview=manual.preview(job.id(),"test");clearInvocations(doris);finished(manual.submit(job.id(),request(preview),"test").id(),"SUCCEEDED");
        verify(doris,never()).action(any(),eq("RESUME"));
        doReturn(List.of(Map.of("Status","RUNNING"))).when(doris).tasks(job.nativeId());clearInvocations(doris);
        var next=manual.preview(job.id(),"test");Operation rejected=finished(manual.submit(job.id(),request(next),"test").id(),"FAILED");
        assertThat(rejected.error()).contains("运行中的 Task");verify(doris,never()).write(anyString());verify(doris,never()).action(any(),anyString());
    }
    @Test void duplicateConcurrentConfirmationsSubmitSqlOnlyOnce()throws Exception {
        var preview=manual.preview(job().id(),"test");var request=request(preview);
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        doAnswer(call->{entered.countDown();assertThat(release.await(5,TimeUnit.SECONDS)).isTrue();return call.callRealMethod();}).when(doris).write(anyString());
        try(ExecutorService pool=Executors.newFixedThreadPool(4)){
            List<Future<Operation>> calls=new ArrayList<>();for(int i=0;i<4;i++)calls.add(pool.submit(()->manual.submit(preview.jobId(),request,"test")));
            Set<String> ids=new HashSet<>();for(var future:calls)ids.add(future.get(5,TimeUnit.SECONDS).id());assertThat(ids).hasSize(1);
            assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(()->manual.submit(preview.jobId(),request(preview),"test")).hasMessageContaining("预览已提交");
            release.countDown();finished(ids.iterator().next(),"SUCCEEDED");verify(doris,times(1)).write(preview.sql());
        }finally{release.countDown();}
    }
    @Test void versionChangedSincePreviewRejectsSubmission() {
        Job before=job();var preview=manual.preview(before.id(),"test");var d=before.versions().getFirst().definition();
        var validation=platform.validate(new Draft(before.id(),before.version(),before.name(),d.target(),d.dateColumn(),d.mode(),d.computeSql(),d.nativeSql(),new Schedule("EVERY",1,"DAY",null,null,null),List.of(),"",null),"test");
        var version=store.version(validation.versionId());store.activate(version,doris.create(version.nativeName(),version.ddl(),version.definition().target()),List.of(),"");clearInvocations(doris);
        assertThatThrownBy(()->manual.submit(before.id(),request(preview),"test")).hasMessageContaining("生效版本已变化");verify(doris,never()).write(anyString());
    }
    @Test void lostWriteAcknowledgementIsQueriedWithoutResendingAndScheduleResumesOnlyAfterResult() {
        Job before=job();var preview=manual.preview(before.id(),"test");
        doAnswer(call->{call.callRealMethod();throw new JdbcDorisGateway.RemoteError(new SQLTimeoutException("ack lost","HYT00"));}).when(doris).write(preview.sql());
        var op=manual.submit(before.id(),request(preview),"test");finished(op.id(),"RUNNING");
        await().atMost(Duration.ofSeconds(5)).untilAsserted(()->assertThat(store.operation(op.id()).error()).contains("提交结果暂未确认"));
        assertThat(store.operation(op.id()).payload().get("sourcePaused")).isEqualTo(true);
        // A request already submitted before service recovery is queried, never re-executed.
        store.recoverInterrupted();await().atMost(Duration.ofSeconds(5)).untilAsserted(()->{manual.refresh(op.id());assertThat(store.operation(op.id()).status()).isEqualTo("SUCCEEDED");});finished(op.id(),"SUCCEEDED");
        verify(doris,times(1)).write(preview.sql());verify(doris).writeStatus(before.target(),preview.label());verify(doris).action(any(),eq("RESUME"));
    }
    @Test void fullSqlColumnListIsPreservedInTheSubmittedStatement() {
        Job before=job();var d=before.versions().getFirst().definition();
        String raw="CREATE JOB full_sql ON SCHEDULE EVERY 1 DAY DO INSERT INTO dws.daily_summary (biz_date,business_code,event_count,amount) "+d.computeSql();
        var validated=platform.validate(new Draft(before.id(),before.version(),before.name(),d.target(),d.dateColumn(),"FULL_SQL","",raw,d.schedule(),List.of(),"",null),"test");
        var version=store.version(validated.versionId());store.activate(version,doris.create(version.nativeName(),version.ddl(),version.definition().target()),List.of(),"");
        var preview=manual.preview(before.id(),"test");assertThat(preview.sql()).contains(" (biz_date,business_code,event_count,amount)");
        finished(manual.submit(before.id(),request(preview),"test").id(),"SUCCEEDED");verify(doris).write(preview.sql());
    }
    @Test void remoteFailureRecordsFullErrorCodeAndSqlState() {
        Job job=job();var preview=manual.preview(job.id(),"test");
        doThrow(new JdbcDorisGateway.RemoteError(new SQLException("Doris permission denied","42000",1105))).when(doris).write(preview.sql());
        Operation result=finished(manual.submit(job.id(),request(preview),"test").id(),"FAILED");
        assertThat(result.error()).contains("Doris permission denied");assertThat(result.payload().get("errorCode")).isEqualTo(1105);assertThat(result.payload().get("sqlState")).isEqualTo("42000");
        assertThat(store.steps(result.id())).singleElement().satisfies(step->assertThat(step.get("status")).isEqualTo("FAILED"));
    }
}
