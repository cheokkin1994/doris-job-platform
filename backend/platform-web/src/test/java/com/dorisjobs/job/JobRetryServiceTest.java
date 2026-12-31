package com.dorisjobs.job;

import com.dorisjobs.DemoDorisGateway;
import com.dorisjobs.PlatformStore;
import com.dorisjobs.PlatformConfig;
import com.dorisjobs.JdbcDorisGateway;

import com.dorisjobs.doris.DorisGateway;

import static com.dorisjobs.model.Models.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:retry_events;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=0", "spring.profiles.active=demo", "platform.job-retry.enabled=false"})
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class JobRetryServiceTest {
    @Autowired PlatformStore store;
    @Autowired PlatformConfig platform;
    @Autowired JobRetryConfig configuredPolicy;
    @Autowired PlatformService platformService;
    @MockitoSpyBean DemoDorisGateway doris;
    MutableClock clock;
    JobRetryService retries;
    Job job;
    DorisGateway.NativeJob source;
    Map<String,List<Map<String,Object>>> taskRows;

    static class MutableClock extends Clock {
        Instant now=Instant.now();
        public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId zone){return Clock.fixed(now,zone);}
        public Instant instant(){return now;}
        void advance(long seconds){now=now.plusSeconds(seconds);}
    }
    @BeforeEach void setup(){
        reset(doris);clock=new MutableClock();taskRows=new ConcurrentHashMap<>();
        job=store.jobs().getFirst();source=doris.jobs().getFirst();
        doAnswer(call->taskRows.getOrDefault(call.getArgument(0),List.of())).when(doris).tasks(anyString());
        retries=new JobRetryService(store,doris,prod(),new JobRetryConfig(true,3,60,5),clock);
        taskRows.put(source.id(),List.of(task(source.id(),"100","FAILED")));
    }
    PlatformConfig prod(){return new PlatformConfig("prod",platform.queryTimeoutSeconds(),platform.queryMaxRows(),platform.maxBackfillDays(),platform.doris(),platform.auth());}
    Map<String,Object> task(String nativeId,String taskId,String status){
        return Map.of("JobId",nativeId,"TaskId",taskId,"Status",status,"CreateTime",LocalDateTime.ofInstant(clock.instant(),ZoneId.of("Asia/Shanghai")).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")),"ErrorMsg",status.equals("FAILED")?"test SQL failure":"");
    }
    Operation operation(){return store.operations().stream().filter(o->o.type().equals("TASK_RETRY")).findFirst().orElseThrow();}
    List<JobRetryAttempt> attempts(){return ((List<?>)operation().payload().get("attempts")).stream().map(a->store.convert(a,JobRetryAttempt.class)).toList();}
    void result(String status){clock.advance(300);JobRetryAttempt current=attempts().getLast();taskRows.put(current.nativeId(),List.of(task(current.nativeId(),"200",status)));}
    void discover(){retries.scan();assertThat(operation().status()).isEqualTo("QUEUED");}

    @Test void retryPollingWaitsFiveMinutesEvenWhenPageRefreshes(){
        discover();clock.advance(60);retries.scan();String nativeId=attempts().getLast().nativeId();
        taskRows.put(nativeId,List.of(task(nativeId,"200","SUCCESS")));clearInvocations(doris);
        clock.advance(299);retries.refresh(operation().id());verify(doris,never()).tasks(nativeId);assertThat(operation().status()).isEqualTo("RUNNING");
        clock.advance(1);retries.refresh(operation().id());verify(doris).tasks(nativeId);assertThat(operation().status()).isEqualTo("SUCCEEDED");
    }
    @Test void restartingPreservesFiveMinuteWaitAndPendingAttemptsWaitAgain(){
        discover();clock.advance(60);retries.scan();String id=operation().id(),nativeId=attempts().getLast().nativeId();
        retries=new JobRetryService(store,doris,prod(),new JobRetryConfig(true,3,60,5),clock);
        clearInvocations(doris);clock.advance(299);retries.refresh(id);verify(doris,never()).tasks(nativeId);
        taskRows.put(nativeId,List.of(task(nativeId,"200","RUNNING")));
        clock.advance(1);retries.refresh(id);verify(doris,times(1)).tasks(nativeId);
        taskRows.put(nativeId,List.of(task(nativeId,"200","SUCCESS")));
        clock.advance(299);retries.refresh(id);verify(doris,times(1)).tasks(nativeId);assertThat(operation().status()).isEqualTo("RUNNING");
        clock.advance(1);retries.refresh(id);verify(doris,times(2)).tasks(nativeId);assertThat(operation().status()).isEqualTo("SUCCEEDED");
    }
    @Test void defaultsAreThreeRetriesOneMinuteApartAndSuccessIsDeduplicated(){
        assertThat(configuredPolicy.maxAttempts()).isEqualTo(3);assertThat(configuredPolicy.delaySeconds()).isEqualTo(60);
        assertThat(configuredPolicy.pollIntervalSeconds()).isEqualTo(1800);
        discover();clock.advance(59);retries.scan();verify(doris,never()).create(startsWith("platform_retry_"),anyString(),anyString());
        clock.advance(1);retries.scan();assertThat(operation().status()).isEqualTo("RUNNING");
        assertThat(attempts()).hasSize(1);assertThat(attempts().getFirst().ddl()).contains("ON SCHEDULE AT CURRENT_TIMESTAMP DO INSERT INTO `dws`.`daily_summary`");
        assertThat(doris.jobs().stream().filter(j->j.id().equals(source.id())).findFirst().orElseThrow().status()).isEqualTo("PAUSED");
        result("SUCCESS");retries.scan();assertThat(operation().status()).isEqualTo("SUCCEEDED");
        retries.scan();clock.advance(600);retries.scan();
        verify(doris,times(1)).create(startsWith("platform_retry_"),anyString(),anyString());
        assertThat(doris.jobs().stream().filter(j->j.id().equals(source.id())).findFirst().orElseThrow().status()).isEqualTo("RUNNING");
    }
    @Test void failedRetryWaitsAnotherMinuteAndStopsAtThreeAttempts(){
        discover();
        for(int i=1;i<=3;i++){
            clock.advance(60);retries.scan();assertThat(attempts()).hasSize(i);
            result("FAILED");retries.scan();assertThat(operation().status()).isEqualTo(i==3?"FAILED":"QUEUED");
            clock.advance(59);retries.scan();assertThat(attempts()).hasSize(i);clock.advance(-59);
        }
        clock.advance(3600);retries.scan();verify(doris,times(3)).create(startsWith("platform_retry_"),anyString(),anyString());
        assertThat(attempts().stream().map(JobRetryAttempt::status)).containsExactly("FAILED","FAILED","FAILED");
        assertThat(new HashSet<>(attempts().stream().map(JobRetryAttempt::name).toList())).hasSize(3);
    }
    @Test void stoppingDuringDelayPreventsAutomaticRetry(){
        discover();retries.stop(operation().id());clock.advance(600);retries.scan();
        assertThat(operation().status()).isEqualTo("STOPPED");verify(doris,never()).create(startsWith("platform_retry_"),anyString(),anyString());
    }
    @Test void stoppingInflightAttemptDoesNotResubmitAfterItFails(){
        discover();clock.advance(60);retries.scan();retries.stop(operation().id());
        assertThat(operation().status()).isEqualTo("RUNNING");result("FAILED");retries.scan();
        assertThat(operation().status()).isEqualTo("STOPPED");clock.advance(600);retries.scan();
        verify(doris,times(1)).create(startsWith("platform_retry_"),anyString(),anyString());
    }
    @Test void unknownSubmissionOutcomeIsOnlyReconciledAfterRestart(){
        doThrow(new IllegalStateException("connection interrupted")).when(doris).create(startsWith("platform_retry_"),anyString(),anyString());
        discover();clock.advance(60);retries.scan();String id=operation().id();
        assertThat(operation().status()).isEqualTo("RUNNING");
        store.recoverInterrupted();assertThat(store.operation(id).status()).isEqualTo("RUNNING");
        retries=new JobRetryService(store,doris,prod(),new JobRetryConfig(true,3,60,5),clock);
        clock.advance(600);retries.scan();retries.scan();
        assertThat(operation().status()).isEqualTo("RUNNING");
        assertThat(operation().payload().get("refreshError").toString()).contains("不重复下发");
        verify(doris,times(1)).create(startsWith("platform_retry_"),anyString(),anyString());
    }
    @Test void lostCreateAcknowledgementFindsSameNamedJobWithoutCreatingAnother(){
        doAnswer(call->{call.callRealMethod();throw new IllegalStateException("lost ack");}).when(doris).create(startsWith("platform_retry_"),anyString(),anyString());
        discover();clock.advance(60);retries.scan();String name=attempts().getFirst().name();
        var actual=doris.jobs().stream().filter(j->j.name().equals(name)).findFirst().orElseThrow();
        taskRows.put(actual.id(),List.of(task(actual.id(),"200","SUCCESS")));
        clock.advance(300);retries.scan();assertThat(operation().status()).isEqualTo("SUCCEEDED");
        assertThat(attempts().getFirst().nativeId()).isEqualTo(actual.id());verify(doris,times(1)).create(startsWith("platform_retry_"),anyString(),anyString());
    }
    @Test void newerNormalExecutionPreventsStaleRetry(){
        discover();taskRows.put(source.id(),List.of(task(source.id(),"100","FAILED"),task(source.id(),"101","SUCCESS")));
        clock.advance(60);retries.scan();assertThat(operation().status()).isEqualTo("STOPPED");verify(doris,never()).create(startsWith("platform_retry_"),anyString(),anyString());
    }
    @Test void externallyPausedJobIsNotResumedOrRetried(){
        doris.action(source,"PAUSE");retries.scan();clock.advance(60);retries.scan();
        assertThat(store.operations()).noneMatch(o->o.type().equals("TASK_RETRY"));verify(doris,never()).action(any(),eq("RESUME"));
    }
    @Test void activeBackfillBlocksDiscoveryAndIsNeverAutomaticallyRetried(){
        var blocked=store.begin("blocked-backfill-001","test","BACKFILL",new LinkedHashMap<>(Map.of("jobId",job.id(),"target",job.target(),"name",job.name())));
        retries.scan();assertThat(store.operations()).noneMatch(o->o.type().equals("TASK_RETRY"));
        store.updateOperation(blocked.id(),"FAILED","manual failure",blocked.payload());
        taskRows.put(source.id(),List.of(task(source.id(),"100","SUCCESS")));
        retries.scan();assertThat(store.operation(blocked.id()).status()).isEqualTo("FAILED");
        verify(doris,never()).writeBatch(anyList());verify(doris,never()).create(startsWith("platform_retry_"),anyString(),anyString());
    }
    @Test void utcTaskTimestampCanRetryWithinShanghaiBusinessDay(){
        Map<String,Object> row=new LinkedHashMap<>(task(source.id(),"100","FAILED"));row.put("CreateTime",clock.instant().toString());
        taskRows.put(source.id(),List.of(row));
        doReturn(List.of(row)).when(doris).tasksForDay(eq(source.id()),any(LocalDate.class));
        discover();clock.advance(60);retries.scan();
        assertThat(operation().status()).isEqualTo("RUNNING");verify(doris,times(1)).create(startsWith("platform_retry_"),anyString(),anyString());
    }
    @Test void relativeDateSqlIsNotReplayedAcrossBusinessDays(){
        discover();clock.advance(86400);retries.scan();
        assertThat(operation().status()).isEqualTo("STOPPED");assertThat(operation().error()).contains("跨业务日");
        verify(doris,never()).create(startsWith("platform_retry_"),anyString(),anyString());
    }
    @Test void cancelledTasksAndDisabledPolicyDoNotTriggerRetries(){
        taskRows.put(source.id(),List.of(task(source.id(),"100","CANCELED")));retries.scan();
        assertThat(store.operations()).noneMatch(o->o.type().equals("TASK_RETRY"));
        taskRows.put(source.id(),List.of(task(source.id(),"100","FAILED")));
        var disabled=new JobRetryService(store,doris,prod(),new JobRetryConfig(false,3,60,5),clock);disabled.scan();
        assertThat(store.operations()).noneMatch(o->o.type().equals("TASK_RETRY"));
    }
    @Test void failedOneTimeJobCanRetryWithoutPausingFinishedSource(){
        Draft old=job.versions().getFirst().definition();
        Draft draft=new Draft(job.id(),job.version(),job.name(),old.target(),old.dateColumn(),"TEMPLATE",old.computeSql(),"",
                new Schedule("AT",null,null,LocalDateTime.now(ZoneId.of("Asia/Shanghai")).plusHours(1).toString(),null,null),List.of(),"one-time test",null);
        var validated=platformService.validate(draft,"test");Version version=store.version(validated.versionId());
        var created=doris.create(version.nativeName(),version.ddl(),version.definition().target());store.activate(version,created,List.of(),"one-time test");
        source=new DorisGateway.NativeJob(created.id(),created.name(),"FINISHED",created.sql());
        doReturn(List.of(source)).when(doris).jobs();taskRows.clear();taskRows.put(source.id(),List.of(task(source.id(),"100","FAILED")));
        discover();clock.advance(60);retries.scan();result("SUCCESS");retries.scan();
        assertThat(operation().status()).isEqualTo("SUCCEEDED");verify(doris,never()).action(any(),eq("PAUSE"));
    }
    @Test void stopDoesNotWaitForInflightCreateAndPreventsNextAttempt()throws Exception{
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        doAnswer(call->{entered.countDown();if(!release.await(5,TimeUnit.SECONDS))throw new AssertionError("create not released");return call.callRealMethod();})
                .when(doris).create(startsWith("platform_retry_"),anyString(),anyString());
        discover();clock.advance(60);
        try(ExecutorService executor=Executors.newSingleThreadExecutor()){
            Future<?> scan=executor.submit(retries::scan);
            try{assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();retries.stop(operation().id());}
            finally{release.countDown();}
            scan.get(5,TimeUnit.SECONDS);
        }
        result("FAILED");retries.scan();clock.advance(600);retries.scan();
        assertThat(operation().status()).isEqualTo("STOPPED");verify(doris,times(1)).create(startsWith("platform_retry_"),anyString(),anyString());
    }
    @Test void discoveryUsesShanghaiDateAndSkipsPreviousDayTasks(){
        clock.now=Instant.parse("2026-11-26T16:30:00Z"); // November 27 in Shanghai.
        Map<String,Object> yesterday=new HashMap<>(task(source.id(),"100","FAILED"));
        yesterday.put("CreateTime","2026-11-26 23:59:59");taskRows.put(source.id(),List.of(yesterday));
        retries.scan();
        assertThat(store.jobRetryOperations()).isEmpty();
        verify(doris).tasksForDay(source.id(),LocalDate.of(2026,11,27));
        taskRows.put(source.id(),List.of(task(source.id(),"101","FAILED")));retries.scan();
        assertThat(operation().payload().get("sourceTaskId")).isEqualTo("101");
    }
    @Test void knownRetriesProgressWithoutWaitingForDiscoveryOrRescanningTodaysTasks(){
        discover();clearInvocations(doris);clock.advance(60);
        retries.progressRetries();
        assertThat(attempts()).hasSize(1);assertThat(operation().status()).isEqualTo("RUNNING");
        verify(doris,never()).tasksForDay(anyString(),any());
        result("SUCCESS");retries.progressRetries();
        assertThat(operation().status()).isEqualTo("SUCCEEDED");
        clearInvocations(doris);retries.progressRetries();verifyNoInteractions(doris);
    }

    @Test void definiteCreateFailureRetriesWithDelayThenRestoresSchedule() {
        discover();
        doThrow(new JdbcDorisGateway.RemoteError(new java.sql.SQLException("CREATE denied", "42000",1142))).when(doris).create(anyString(),anyString(),anyString());
        for(int i=1;i<=3;i++){
            clock.advance(59);retries.refresh(operation().id());verify(doris,times(i-1)).create(anyString(),anyString(),anyString());
            clock.advance(1);retries.refresh(operation().id());
            assertThat(attempts()).hasSize(i);assertThat(attempts().getLast().status()).isEqualTo("FAILED");
            assertThat(operation().status()).isEqualTo(i<3?"QUEUED":"FAILED");
        }
        assertThat(doris.jobs().stream().filter(j->j.id().equals(source.id())).findFirst().orElseThrow().status()).isEqualTo("RUNNING");
        clock.advance(600);retries.refresh(operation().id());verify(doris,times(3)).create(anyString(),anyString(),anyString());
    }
    @Test void uncertainCreateFailureIsOnlyLookedUpAndNeverResubmitted() {
        discover();
        doThrow(new JdbcDorisGateway.RemoteError(new java.sql.SQLTimeoutException("Timed out", "HYT00"))).when(doris).create(anyString(),anyString(),anyString());
        clock.advance(60);retries.refresh(operation().id());
        for(int i=0;i<3;i++){clock.advance(300);retries.refresh(operation().id());}
        assertThat(operation().status()).isEqualTo("RUNNING");assertThat(attempts()).hasSize(1);
        verify(doris,times(1)).create(anyString(),anyString(),anyString());
    }
}
