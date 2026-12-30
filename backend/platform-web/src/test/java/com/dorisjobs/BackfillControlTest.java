package com.dorisjobs;

import com.dorisjobs.doris.DorisGateway;
import com.dorisjobs.job.PlatformService;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.awaitility.Awaitility.await;
import static com.dorisjobs.model.Models.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:backfill_control;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "spring.profiles.active=demo"})
@AutoConfigureMockMvc
class BackfillControlTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired PlatformStore store;
    @Autowired PlatformService service;
    @Autowired JdbcTemplate db;
    @MockitoSpyBean DemoDorisGateway doris;

    JsonNode postJson(String path,Object body)throws Exception{
        return mapper.readTree(mvc.perform(post(path).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(body)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }
    Map<String,Object> definition(String mode,int size,int days){
        Job job=store.jobs().getFirst();Draft source=job.versions().getFirst().definition();
        LocalDate end=LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(1);
        return Map.of("jobId",job.id(),"version",job.version(),"environment","TEST","mode",mode,"batchSize",size,"templateMode","SINGLE_DAY", "start",end.minusDays(days-1).toString(),"end",end.toString(),"sql",source.computeSql().replace("DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY)","${dt}"));
    }
    String submit(String mode,int size,int days)throws Exception{
        JsonNode preview=postJson("/api/backfills/preview",definition(mode,size,days));
        assertThat(preview.at("/definition/batchSize").asInt()).isEqualTo("DAILY".equals(mode)?1:size);
        return postJson("/api/backfills",Map.of("token",preview.get("token").asText(),"confirmed",true,"requestKey",UUID.randomUUID().toString())).get("id").asText();
    }
    Operation finished(String id,String expected){
        await().atMost(Duration.ofSeconds(10)).untilAsserted(()->assertThat(store.operation(id).status()).isEqualTo(expected));
        return store.operation(id);
    }
    List<BackfillStep> steps(Operation op){return ((List<?>)op.payload().get("steps")).stream().map(s->store.convert(s,BackfillStep.class)).toList();}

    @Test void splitsIntoBoundedBatchesAndRejectsInvalidSizes()throws Exception{
        List<List<String>> batches=new CopyOnWriteArrayList<>();
        doAnswer(call->{batches.add(List.copyOf(call.getArgument(0)));return call.callRealMethod();}).when(doris).writeBatch(anyList());
        String id=submit("BATCH",2,5);
        List<BackfillStep> dates=steps(finished(id,"SUCCEEDED"));
        assertThat(batches.stream().map(List::size)).containsExactly(2,2,1);
        assertThat(batches.stream().flatMap(List::stream).toList()).containsExactlyElementsOf(dates.stream().map(BackfillStep::sql).toList());
        for(int size:new int[]{0,-1,101})mvc.perform(post("/api/backfills/preview").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(definition("BATCH",size,2)))).andExpect(status().isBadRequest());
        Map<String,Object> fractional=new HashMap<>(definition("BATCH",2,2));fractional.put("batchSize",1.5);
        mvc.perform(post("/api/backfills/preview").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(fractional))).andExpect(status().isBadRequest());
    }

    @ParameterizedTest @ValueSource(strings={"DAILY","BATCH"})
    void stopAppliesToWholeRequestAndLeavesInflightBatchAlone(String mode)throws Exception{
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);AtomicInteger submissions=new AtomicInteger();
        doAnswer(call->{submissions.incrementAndGet();entered.countDown();if(!release.await(10,TimeUnit.SECONDS))throw new AssertionError("batch not released");return call.callRealMethod();}).when(doris).writeBatch(anyList());
        String id=submit(mode,2,5);
        try{
            assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
            postJson("/api/operations/"+id+"/stop",Map.of());
            Operation stopped=store.operation(id);
            assertThat(stopped.payload().get("stopRequested")).isEqualTo(true);
            assertThat(steps(stopped).stream().filter(s->"RUNNING".equals(s.status()))).hasSize(mode.equals("DAILY")?1:2);
            assertThat(steps(stopped).stream().filter(s->"STOPPED".equals(s.status()))).hasSize(mode.equals("DAILY")?4:3);
            postJson("/api/operations/"+id+"/stop",Map.of());
        }finally{release.countDown();}
        Operation done=finished(id,"STOPPED");
        assertThat(steps(done).stream().filter(s->"SUCCEEDED".equals(s.status()))).hasSize(mode.equals("DAILY")?1:2);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM backfill_attempt WHERE request_id=? AND status='STOPPED' AND submitted_at IS NOT NULL",Integer.class,id)).isZero();
        service.runs(true);service.operation(id,true);
        assertThat(submissions).hasValue(1);
    }

    @Test void reloadUsesRemoteResultsAndRetryOnlyResendsFailedDate()throws Exception{
        AtomicInteger submissions=new AtomicInteger();List<List<String>> batches=new CopyOnWriteArrayList<>();
        doAnswer(call->{List<String> sqls=List.copyOf(call.getArgument(0));batches.add(sqls);
            if(submissions.incrementAndGet()==1)return sqls.stream().map(sql->new DorisGateway.WriteResult("RUNNING",null,null,null)).toList();
            return call.callRealMethod();
        }).when(doris).writeBatch(anyList());
        String id=submit("BATCH",2,2);
        await().atMost(Duration.ofSeconds(5)).until(()->submissions.get()==1);
        doThrow(new IllegalStateException("Doris unavailable")).when(doris).writeStatus(anyString(),anyString());
        service.runs(false);
        assertThat(store.operation(id).status()).isEqualTo("RUNNING");
        assertThat(store.operation(id).payload().get("refreshError").toString()).contains("状态更新失败");
        List<BackfillStep> original=steps(store.operation(id));
        doAnswer(call->new DorisGateway.WriteResult(call.getArgument(1).equals(original.getFirst().label())?"SUCCEEDED":"FAILED","remote failure",null,null)).when(doris).writeStatus(anyString(),anyString());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(()->{service.runs(false);assertThat(store.operation(id).status()).isEqualTo("FAILED");});
        assertThat(store.operation(id).payload().get("summaryStatus")).isEqualTo("FAILED");
        assertThat(store.operation(id).payload()).doesNotContainKey("refreshError");
        postJson("/api/operations/"+id+"/retry",Map.of());
        List<BackfillStep> retried=steps(finished(id,"SUCCEEDED"));
        assertThat(batches).hasSize(2);assertThat(batches.get(1)).hasSize(1);
        assertThat(retried.getFirst().label()).isEqualTo(original.getFirst().label());
        assertThat(retried.get(1).attempt()).isEqualTo(2);
        assertThat(retried.get(1).label()).isNotEqualTo(original.get(1).label());
        assertThat(batches.get(1).getFirst()).contains(retried.get(1).label());
    }

    @Test void stopWhileRemoteResultIsOutstandingPreventsContinuation()throws Exception{
        doAnswer(call->{List<String> sqls=call.getArgument(0);return sqls.stream().map(sql->new DorisGateway.WriteResult("RUNNING",null,null,null)).toList();}).when(doris).writeBatch(anyList());
        String id=submit("BATCH",2,4);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(()->assertThat(steps(store.operation(id)).stream().filter(s->"RUNNING".equals(s.status()))).hasSize(2));
        postJson("/api/operations/"+id+"/stop",Map.of());
        doReturn(new DorisGateway.WriteResult("SUCCEEDED",null,null,null)).when(doris).writeStatus(anyString(),anyString());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(()->{service.runs(false);assertThat(store.operation(id).status()).isEqualTo("STOPPED");});
        assertThat(steps(store.operation(id)).stream().filter(s->"SUCCEEDED".equals(s.status()))).hasSize(2);
        verify(doris,times(1)).writeBatch(anyList());
    }

    @Test void dailyWaitsForRemoteSuccessBeforeNextDate()throws Exception{
        AtomicInteger batches=new AtomicInteger();
        doAnswer(call->{if(batches.incrementAndGet()==1)return List.of(new DorisGateway.WriteResult("RUNNING",null,null,null));return call.callRealMethod();}).when(doris).writeBatch(anyList());
        doReturn(new DorisGateway.WriteResult("RUNNING",null,null,null)).when(doris).writeStatus(anyString(),anyString());
        String id=submit("DAILY",10,3);
        await().atMost(Duration.ofSeconds(5)).until(()->batches.get()==1);
        service.runs(false);assertThat(batches).hasValue(1);
        doReturn(new DorisGateway.WriteResult("SUCCEEDED",null,null,null)).when(doris).writeStatus(anyString(),anyString());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(()->{service.runs(false);assertThat(store.operation(id).status()).isEqualTo("SUCCEEDED");});
        assertThat(batches).hasValue(3);
        assertThat(steps(store.operation(id)).stream().map(BackfillStep::date)).isSorted();
    }

    @Test void restartStopsQueuedDatesAndOnlyQueriesPreviouslySubmittedDates()throws Exception{
        String id=submit("BATCH",2,4);Operation completed=finished(id,"SUCCEEDED");
        List<BackfillStep> all=new ArrayList<>(steps(completed));
        for(int i=0;i<all.size();i++){var s=all.get(i);all.set(i,new BackfillStep(s.date(),s.partition(),s.label(),s.sql(),i<2?"RUNNING":"QUEUED",s.attempt(),null,null,null,null));}
        completed.payload().put("steps",all);store.updateOperation(id,"RUNNING",null,completed.payload());
        service.ready();
        assertThat(steps(store.operation(id)).stream().filter(s->"STOPPED".equals(s.status()))).hasSize(2);
        doReturn(new DorisGateway.WriteResult("SUCCEEDED",null,null,null)).when(doris).writeStatus(anyString(),anyString());
        service.runs(false);assertThat(store.operation(id).status()).isEqualTo("STOPPED");
        verify(doris,times(2)).writeBatch(anyList());
        verify(doris,times(2)).writeStatus(anyString(),anyString());
    }
    @Test void retriesOneFailedDateThenOnlySelectedRemainingFailures()throws Exception{
        doAnswer(call->{List<String> sqls=call.getArgument(0);return sqls.stream().map(sql->new DorisGateway.WriteResult("FAILED","remote failure",null,null)).toList();}).when(doris).writeBatch(anyList());
        String id=submit("BATCH",3,3);List<BackfillStep> original=steps(finished(id,"FAILED"));
        List<List<String>> batches=new CopyOnWriteArrayList<>();
        doAnswer(call->{batches.add(List.copyOf(call.getArgument(0)));return call.callRealMethod();}).when(doris).writeBatch(anyList());
        postJson("/api/operations/"+id+"/retry",Map.of("dates",List.of(original.get(1).date())));
        List<BackfillStep> afterSingle=steps(finished(id,"FAILED"));
        assertThat(batches).hasSize(1);assertThat(batches.getFirst()).hasSize(1);
        assertThat(afterSingle.get(1).status()).isEqualTo("SUCCEEDED");assertThat(afterSingle.get(1).attempt()).isEqualTo(2);
        assertThat(afterSingle.getFirst().label()).isEqualTo(original.getFirst().label());assertThat(afterSingle.get(2).label()).isEqualTo(original.get(2).label());
        postJson("/api/operations/"+id+"/retry",Map.of("dates",List.of(original.getFirst().date(),original.get(2).date())));
        List<BackfillStep> finalSteps=steps(finished(id,"SUCCEEDED"));
        assertThat(batches.get(1)).hasSize(2);assertThat(finalSteps.stream().map(BackfillStep::attempt)).containsExactly(2,2,2);
        assertThat(finalSteps.get(1).label()).isEqualTo(afterSingle.get(1).label());
    }
    @Test void dailySelectionDoesNotStopAtUnselectedOldFailures()throws Exception{
        doAnswer(call->{List<String> sqls=call.getArgument(0);return sqls.stream().map(sql->new DorisGateway.WriteResult("FAILED","remote failure",null,null)).toList();}).when(doris).writeBatch(anyList());
        String id=submit("BATCH",3,3);Operation failed=finished(id,"FAILED");List<BackfillStep> original=steps(failed);
        Map<String,Object> definition=new LinkedHashMap<>(store.object(store.json(failed.payload().get("backfill"))));definition.put("mode","DAILY");
        failed.payload().put("backfill",definition);store.updateOperation(id,"FAILED",failed.error(),failed.payload());
        List<List<String>> batches=new CopyOnWriteArrayList<>();
        doAnswer(call->{batches.add(List.copyOf(call.getArgument(0)));return call.callRealMethod();}).when(doris).writeBatch(anyList());
        postJson("/api/operations/"+id+"/retry",Map.of("dates",List.of(original.get(2).date(),original.get(1).date())));
        List<BackfillStep> result=steps(finished(id,"FAILED"));
        assertThat(result.stream().map(BackfillStep::status)).containsExactly("FAILED","SUCCEEDED","SUCCEEDED");
        assertThat(batches.stream().map(List::size)).containsExactly(1,1);
        assertThat(batches.getFirst().getFirst()).contains(result.get(1).label());
    }
    @Test void invalidSelectionIsRejectedWithoutCreatingNewAttempts()throws Exception{
        doReturn(List.of(new DorisGateway.WriteResult("SUCCEEDED",null,null,null),new DorisGateway.WriteResult("FAILED","remote failure",null,null))).when(doris).writeBatch(anyList());
        String id=submit("BATCH",2,2);List<BackfillStep> original=steps(finished(id,"FAILED"));
        for(Object dates:List.of(List.of(),List.of(original.getFirst().date()),List.of(original.get(1).date(),original.getFirst().date()),List.of("1900-01-01"),List.of("invalid-date"),Arrays.asList((Object)null))){
            mvc.perform(post("/api/operations/"+id+"/retry").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(Map.of("dates",dates)))).andExpect(status().isBadRequest());
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM backfill_attempt WHERE request_id=?",Integer.class,id)).isEqualTo(2);
        verify(doris,times(1)).writeBatch(anyList());
    }
    @Test void retryingOneDailyFailureDoesNotSubmitOtherUnexecutedDates()throws Exception{
        doReturn(List.of(new DorisGateway.WriteResult("FAILED","remote failure",null,null))).when(doris).writeBatch(anyList());
        String id=submit("DAILY",1,3);List<BackfillStep> original=steps(finished(id,"FAILED"));
        assertThat(original.stream().map(BackfillStep::status)).containsExactly("FAILED","QUEUED","QUEUED");
        doCallRealMethod().when(doris).writeBatch(anyList());
        postJson("/api/operations/"+id+"/retry",Map.of("dates",List.of(original.getFirst().date())));
        List<BackfillStep> result=steps(finished(id,"STOPPED"));
        assertThat(result.stream().map(BackfillStep::status)).containsExactly("SUCCEEDED","STOPPED","STOPPED");
        assertThat(result.stream().map(BackfillStep::attempt)).containsExactly(2,1,1);
        verify(doris,times(2)).writeBatch(anyList());
    }
    @Test void interactiveDemoPersistsRealAttemptsAndCanActuallyRetry()throws Exception{
        JsonNode created=postJson("/api/demo/backfill-retry-example",Map.of());String id=created.get("id").asText();
        Operation example=store.operation(id);assertThat(example.payload().get("demoRetryExample")).isEqualTo(true);
        assertThat(example.payload()).doesNotContainKey("example");
        List<BackfillStep> failed=steps(example).stream().filter(step->step.status().equals("FAILED")).toList();assertThat(failed).hasSize(2);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM backfill_attempt WHERE request_id=?",Integer.class,id)).isEqualTo(3);
        postJson("/api/operations/"+id+"/retry",Map.of("dates",List.of(failed.getFirst().date())));
        finished(id,"FAILED");
        postJson("/api/operations/"+id+"/retry",Map.of("dates",List.of(failed.get(1).date())));
        assertThat(steps(finished(id,"SUCCEEDED")).stream().map(BackfillStep::attempt)).containsExactly(1,2,2);
        verify(doris,times(2)).writeBatch(anyList());
    }
}
