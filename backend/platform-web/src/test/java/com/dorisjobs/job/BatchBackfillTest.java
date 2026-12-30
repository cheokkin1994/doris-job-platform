package com.dorisjobs.job;

import com.dorisjobs.DemoDorisGateway;
import com.dorisjobs.PlatformStore;

import com.dorisjobs.doris.DorisGateway;
import static com.dorisjobs.model.Models.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:batch_${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","spring.profiles.active=demo"})
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class BatchBackfillTest {
    @Autowired BatchBackfillService batch;
    @Autowired PlatformService platform;
    @Autowired PlatformStore store;
    @MockitoSpyBean DemoDorisGateway doris;
    List<Job> jobs(){
        Job first=store.jobs().getFirst();Draft old=first.versions().getFirst().definition();
        var validation=platform.validate(new Draft(null,0,"second","dws_test.daily_summary",old.dateColumn(),"TEMPLATE",old.computeSql(),"",new Schedule("EVERY",1,"DAY",null,null,null),List.of(),"",null),"test");
        var version=store.version(validation.versionId());store.activate(version,doris.create(version.nativeName(),version.ddl(),version.definition().target()),List.of(),"");return List.of(first,store.job(validation.jobId()));
    }
    BatchBackfill definition(List<Job> jobs){LocalDate today=LocalDate.now(ZoneId.of("Asia/Shanghai"));return new BatchBackfill(jobs.stream().map(j->new Backfill(j.id(),j.version(),"PROD","DAILY","SINGLE_DAY",today,today,batch.template(j.id(),j.version()).get("sql"),1)).toList());}
    @Test void todayCanBeRebuiltForMultipleJobsOnlyAfterConfirmationAndReplaysDoNotResubmit(){
        List<Job> jobs=jobs();clearInvocations(doris);var preview=batch.preview(definition(jobs),"test");assertThat(preview.issues()).isEmpty();assertThat(preview.jobs()).hasSize(2);
        verify(doris,never()).writeBatch(anyList());verify(doris,never()).ensurePartition(anyString(),anyString(),any(LocalDate.class));
        var request=new BatchBackfillSubmit(preview.token(),true,UUID.randomUUID().toString());
        assertThatThrownBy(()->batch.submit(new BatchBackfillSubmit(preview.token(),false,request.requestKey()),"test")).hasMessageContaining("确认");
        var operations=batch.submit(request,"test");
        await().atMost(Duration.ofSeconds(8)).untilAsserted(()->{for(var op:operations)assertThat(store.operation(op.id()).status()).isEqualTo("SUCCEEDED");});
        assertThat(operations.stream().map(o->o.payload().get("groupId")).distinct()).containsExactly(preview.token());
        assertThat(new BatchBackfillService(platform,store).submit(request,"test").stream().map(Operation::id)).containsExactlyElementsOf(operations.stream().map(Operation::id).toList());
        assertThatThrownBy(()->batch.submit(new BatchBackfillSubmit(preview.token(),true,UUID.randomUUID().toString()),"test")).hasMessageContaining("已提交");
        verify(doris,times(2)).writeBatch(anyList());for(var job:jobs)assertThat(store.job(job.id()).version()).isEqualTo(job.version());
    }
    @Test void aBatchLargerThanWorkerQueueRunsEveryJobWithoutQueueOverflow(){
        Draft source=store.jobs().getFirst().versions().getFirst().definition();
        LocalDate day=LocalDate.now(ZoneId.of("Asia/Shanghai"));
        List<BackfillPreview> previews=new ArrayList<>();
        for(int i=0;i<140;i++){
            String target="dws.batch_"+i,name="queue_test_"+i;
            Draft draft=new Draft(null,0,name,target,source.dateColumn(),"TEMPLATE",source.computeSql(),"",new Schedule("EVERY",1,"DAY",null,null,null),List.of(),"",null);
            var validated=store.saveValidated(draft,name,"CREATE JOB "+name,"test");
            var version=store.version(validated.versionId());
            store.activate(version,doris.create(name,version.ddl(),target),List.of(),"");
            Backfill definition=new Backfill(validated.jobId(),1,"PROD","DAILY","SINGLE_DAY",day,day,"SELECT ${dt}",1);
            previews.add(new BackfillPreview(UUID.randomUUID().toString(),definition,target,List.of(new BackfillStep(day.toString(),"p1","label_"+i,"INSERT ...","QUEUED",1,null,null,null,null))));
        }
        platform.retainBatchPreviews(previews);
        doReturn(new DorisGateway.PartitionPlan("p1",null)).when(doris).planPartition(anyString(),anyString(),any());
        doReturn(List.of(new DorisGateway.WriteResult("SUCCEEDED",null,null,null))).when(doris).writeBatch(anyList());
        List<BackfillSubmit> submissions=previews.stream().map(p->new BackfillSubmit(p.token(),true,UUID.randomUUID().toString())).toList();
        var operations=platform.submitBackfills(submissions,"test","large-batch",UUID.randomUUID().toString());
        assertThat(operations).hasSize(140);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(()->{
            for(var op:operations)assertThat(store.operation(op.id()).status()).isEqualTo("SUCCEEDED");
        });
        verify(doris,times(140)).writeBatch(anyList());
    }
    @Test void anyInvalidTemplatePreventsBatchSubmission(){
        var definitions=new ArrayList<>(definition(jobs()).jobs());var old=definitions.getLast();definitions.set(1,new Backfill(old.jobId(),old.version(),old.environment(),old.mode(),old.templateMode(),old.start(),old.end(),"SELECT 1",1));
        int before=store.operations().size();var preview=batch.preview(new BatchBackfill(definitions),"test");assertThat(preview.issues()).hasSize(1);
        assertThatThrownBy(()->batch.submit(new BatchBackfillSubmit(preview.token(),true,UUID.randomUUID().toString()),"test")).hasMessageContaining("预览不存在");
        assertThat(store.operations()).hasSize(before);verify(doris,never()).writeBatch(anyList());
    }
    @Test void aConflictOnLaterJobRollsBackAllNewRequestsBeforeAnySqlIsEnqueued(){
        var jobs=jobs();var preview=batch.preview(definition(jobs),"test");Job blocked=jobs.getLast();
        Operation ongoing=store.begin(UUID.randomUUID().toString(),"test","MANUAL_RUN",Map.of("jobId",blocked.id(),"target",blocked.target()));
        int before=store.operations().size();
        try{assertThatThrownBy(()->batch.submit(new BatchBackfillSubmit(preview.token(),true,UUID.randomUUID().toString()),"test")).hasMessageContaining("未完成操作");assertThat(store.operations()).hasSize(before);verify(doris,never()).writeBatch(anyList());}
        finally{store.updateOperation(ongoing.id(),"FAILED","test cleanup",ongoing.payload());}
    }
}
