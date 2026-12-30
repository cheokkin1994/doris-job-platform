package com.dorisjobs;

import com.dorisjobs.doris.DorisGateway;
import com.dorisjobs.job.PlatformService;
import com.dorisjobs.job.QueryService;

import static com.dorisjobs.model.Models.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** Failure injection at the Doris boundary; platform state is stored in an isolated H2 database. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:operation_failures;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=0",
    "spring.profiles.active=demo",
    "platform.job-retry.enabled=false"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class OperationFailureTest {
    private static final String ACTOR = "failure-test";
    private static final Duration WAIT = Duration.ofSeconds(8);

    @Autowired PlatformService service;
    @Autowired PlatformStore store;
    @Autowired QueryService queries;
    @Autowired JdbcTemplate db;
    @MockitoSpyBean DemoDorisGateway doris;

    private Job job;
    private DorisGateway.NativeJob source;

    private record Candidate(Version version, Publish request) {}

    @BeforeEach void setUp() {
        job = store.jobs().getFirst();
        source = doris.jobs().stream().filter(j -> j.id().equals(job.nativeId())).findFirst().orElseThrow();
        clearInvocations(doris);
    }

    private Candidate candidate() {
        Draft original = job.versions().stream().filter(v -> v.number() == job.version()).findFirst().orElseThrow().definition();
        Draft edit = new Draft(job.id(), job.version(), "失败测试候选版本", original.target(),
            original.dateColumn(), "TEMPLATE", original.computeSql(), "",
            new Schedule("EVERY", 1, "DAY", null, null, null),
            job.tags().stream().map(Tag::id).toList(), "测试发布", null);
        Validation validation = service.validate(edit, ACTOR);
        QueryService.Query trial = queries.start(null, validation.versionId(), validation.token());
        await().pollInterval(Duration.ofMillis(20)).atMost(WAIT)
            .untilAsserted(() -> assertThat(trial.status).isEqualTo("SUCCEEDED"));
        return new Candidate(store.version(validation.versionId()), new Publish(validation.versionId(),
            validation.token(), trial.id, true, "测试发布", edit.tagIds(), UUID.randomUUID().toString()));
    }

    private Publish differentSubmission(Candidate candidate, String key, String note) {
        Publish request = candidate.request();
        return new Publish(request.versionId(), request.token(), request.queryId(), request.confirmed(),
            note, request.tagIds(), key);
    }

    private Operation finished(String id, String status) {
        await().pollInterval(Duration.ofMillis(20)).atMost(WAIT)
            .untilAsserted(() -> assertThat(store.operation(id).status()).isEqualTo(status));
        return store.operation(id);
    }

    private List<BackfillStep> steps(String id) {
        return ((List<?>) store.operation(id).payload().get("steps")).stream()
            .map(value -> store.convert(value, BackfillStep.class)).toList();
    }

    private BackfillPreview backfill(String environment, int days, int batchSize) {
        LocalDate end = LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(1);
        String sql = PlatformService.SAMPLE_SQL.replace("DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY)", "${dt}");
        return service.preview(new Backfill(job.id(), job.version(), environment, "BATCH", "SINGLE_DAY",
            end.minusDays(days - 1), end, sql, batchSize));
    }

    private JdbcDorisGateway.RemoteError disconnected() {
        return new JdbcDorisGateway.RemoteError(new SQLException("Doris response lost", "08006", 0));
    }

    @Test void rejectedPauseLeavesOldVersionActiveAndNeverDropsOrCreatesJobs() {
        Candidate candidate = candidate();
        doThrow(new JdbcDorisGateway.RemoteError(new SQLException("Access denied for PAUSE", "42000", 1142)))
            .when(doris).action(any(), eq("PAUSE"));

        Operation op = service.publish(candidate.request(), ACTOR);
        Operation failed = finished(op.id(), "FAILED");

        assertThat(failed.error()).contains("Access denied");
        assertThat(store.job(job.id()).version()).isEqualTo(job.version());
        assertThat(store.version(candidate.version().id()).publishedAt()).isNull();
        assertThat(doris.jobs()).contains(source);
        verify(doris, never()).action(any(), eq("DROP"));
        verify(doris, never()).create(anyString(), anyString(), anyString());
    }

    @Test void failedCreateAfterDroppingOldJobStaysPendingAndBlocksConflictingPublication() {
        Candidate candidate = candidate();
        doThrow(new JdbcDorisGateway.RemoteError(new SQLException("Invalid CREATE JOB", "42000", 1105)))
            .when(doris).create(eq(candidate.version().nativeName()), anyString(), eq(candidate.version().definition().target()));

        Operation op = service.publish(candidate.request(), ACTOR);
        Operation pending = finished(op.id(), "PENDING_CONFIRMATION");

        assertThat(pending.error()).contains("旧调度已删除", "Invalid CREATE JOB");
        assertThat(doris.jobs()).noneMatch(j -> j.id().equals(source.id()));
        assertThat(store.job(job.id()).version()).isEqualTo(job.version());
        assertThat(store.version(candidate.version().id()).publishedAt()).isNull();
        assertThat(service.publish(candidate.request(), ACTOR).id()).isEqualTo(op.id());
        assertThatThrownBy(() -> service.publish(differentSubmission(candidate, UUID.randomUUID().toString(), "另一次发布"), ACTOR))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("未完成操作");
        assertThat(service.reconcile(op.id()).status()).isEqualTo("PENDING_CONFIRMATION");
        verify(doris, times(1)).action(any(), eq("DROP"));
        verify(doris, times(1)).create(eq(candidate.version().nativeName()), anyString(), eq(candidate.version().definition().target()));
    }

    @Test void lostCreateAcknowledgementIsReconciledWithoutCreatingAnotherJob() {
        Candidate candidate = candidate();
        doAnswer(call -> { call.callRealMethod(); throw disconnected(); })
            .when(doris).create(eq(candidate.version().nativeName()), anyString(), eq(candidate.version().definition().target()));

        Operation op = service.publish(candidate.request(), ACTOR);
        finished(op.id(), "PENDING_CONFIRMATION");
        DorisGateway.NativeJob created = doris.jobs().stream()
            .filter(j -> j.name().equals(candidate.version().nativeName())).findFirst().orElseThrow();
        assertThat(store.job(job.id()).version()).isEqualTo(job.version());

        assertThat(service.reconcile(op.id()).status()).isEqualTo("SUCCEEDED");
        assertThat(store.job(job.id()).nativeId()).isEqualTo(created.id());
        assertThat(store.job(job.id()).version()).isEqualTo(job.version()+1);
        assertThat(store.version(candidate.version().id()).number()).isEqualTo(job.version()+1);
        assertThat(store.version(candidate.version().id()).publishedAt()).isNotNull();
        assertThat(service.publish(candidate.request(), ACTOR).id()).isEqualTo(op.id());
        verify(doris, times(1)).create(eq(candidate.version().nativeName()), anyString(), eq(candidate.version().definition().target()));
        verify(doris, times(1)).action(any(), eq("DROP"));
    }

    @Test void pendingPublicationIsNotResentDuringStartupRecovery() {
        Candidate candidate = candidate();
        doThrow(disconnected()).when(doris).create(eq(candidate.version().nativeName()), anyString(), eq(candidate.version().definition().target()));
        Operation op = service.publish(candidate.request(), ACTOR);
        finished(op.id(), "PENDING_CONFIRMATION");

        service.ready();
        assertThat(service.reconcile(op.id()).status()).isEqualTo("PENDING_CONFIRMATION");
        assertThat(store.job(job.id()).version()).isEqualTo(job.version());
        verify(doris, times(1)).create(eq(candidate.version().nativeName()), anyString(), eq(candidate.version().definition().target()));
    }

    @Test void concurrentDuplicatePublicationSharesOneOperationWhileCreateIsInFlight() throws Exception {
        Candidate candidate = candidate();
        int initialOperations = store.operations().size();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("CREATE was not released");
            return call.callRealMethod();
        }).when(doris).create(eq(candidate.version().nativeName()), anyString(), eq(candidate.version().definition().target()));

        Operation op = service.publish(candidate.request(), ACTOR);
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            try (ExecutorService clients = Executors.newFixedThreadPool(4)) {
                List<Future<Operation>> responses = new ArrayList<>();
                for (int i = 0; i < 4; i++) responses.add(clients.submit(() -> service.publish(candidate.request(), ACTOR)));
                for (Future<Operation> response : responses) assertThat(response.get(3, TimeUnit.SECONDS).id()).isEqualTo(op.id());
            }
            assertThat(store.operations()).hasSize(initialOperations + 1);
            assertThatThrownBy(() -> service.publish(differentSubmission(candidate, candidate.request().requestKey(), "不同内容"), ACTOR))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("相同请求标识");
        } finally {
            release.countDown();
        }
        finished(op.id(), "SUCCEEDED");
        verify(doris, times(1)).create(eq(candidate.version().nativeName()), anyString(), eq(candidate.version().definition().target()));
        verify(doris, times(1)).action(any(), eq("DROP"));
    }

    @Test void lostPauseAcknowledgementOnlyQueriesResultOnReconciliation() {
        doAnswer(call -> { call.callRealMethod(); throw disconnected(); }).when(doris).action(any(), eq("PAUSE"));
        Action request = new Action("PAUSE", null, UUID.randomUUID().toString());

        Operation op = service.action(job.id(), request, ACTOR);
        finished(op.id(), "PENDING_CONFIRMATION");
        assertThat(service.action(job.id(), request, ACTOR).id()).isEqualTo(op.id());
        assertThat(service.reconcile(op.id()).status()).isEqualTo("SUCCEEDED");
        assertThat(store.job(job.id()).status()).isEqualTo("PAUSED");
        verify(doris, times(1)).action(any(), eq("PAUSE"));
    }

    @Test void lostDeleteAcknowledgementPreservesSameNamedReplacementAndOriginalHistory() {
        doAnswer(call -> { call.callRealMethod(); throw disconnected(); }).when(doris).action(any(), eq("DROP"));
        Action request = new Action("DELETE", job.name(), UUID.randomUUID().toString());
        Operation op = service.action(job.id(), request, ACTOR);
        finished(op.id(), "PENDING_CONFIRMATION");
        DorisGateway.NativeJob replacement = doris.create(source.name(), source.sql(), job.target());
        assertThat(replacement.id()).isNotEqualTo(source.id());

        assertThat(service.reconcile(op.id()).status()).isEqualTo("SUCCEEDED");
        assertThat(store.job(job.id()).status()).isEqualTo("DELETED");
        assertThat(store.job(job.id()).versions()).extracting(Version::id).containsAll(job.versions().stream().map(Version::id).toList());
        assertThat(doris.jobs()).contains(replacement);
        assertThat(service.action(job.id(), request, ACTOR).id()).isEqualTo(op.id());
        verify(doris, times(1)).action(any(), eq("DROP"));
        verify(doris, never()).action(eq(replacement), anyString());
    }

    @Test void mixedBatchPersistsRawErrorsAndRetryNeverReplaysSuccessfulDates() {
        BackfillPreview preview = backfill("TEST", 3, 3);
        String rawError = "errCode = 2, detailMessage = target partition is missing\nDoris diagnostic detail";
        doReturn(List.of(new DorisGateway.WriteResult("SUCCEEDED", null, null, null),
            new DorisGateway.WriteResult("FAILED", rawError, 1105, "HY000"),
            new DorisGateway.WriteResult("SUCCEEDED", null, null, null))).when(doris).writeBatch(anyList());
        Operation op = service.submitBackfill(new BackfillSubmit(preview.token(), true, UUID.randomUUID().toString()), ACTOR);
        finished(op.id(), "FAILED");
        List<BackfillStep> original = steps(op.id());

        assertThat(original).extracting(BackfillStep::status).containsExactly("SUCCEEDED", "FAILED", "SUCCEEDED");
        assertThat(original.get(1).error()).isEqualTo(rawError);
        assertThat(original.get(1).errorCode()).isEqualTo(1105);
        assertThat(original.get(1).sqlState()).isEqualTo("HY000");
        assertThat(db.queryForObject("SELECT error_message FROM backfill_attempt WHERE request_id=? AND unit_key=?", String.class,
            op.id(), original.get(1).date())).isEqualTo(rawError);

        List<List<String>> retriedSql = new CopyOnWriteArrayList<>();
        doAnswer(call -> { retriedSql.add(List.copyOf(call.getArgument(0))); return call.callRealMethod(); })
            .when(doris).writeBatch(anyList());
        service.retry(op.id());
        finished(op.id(), "SUCCEEDED");
        List<BackfillStep> result = steps(op.id());
        assertThat(retriedSql).hasSize(1);
        assertThat(retriedSql.getFirst()).containsExactly(result.get(1).sql());
        assertThat(result.getFirst()).isEqualTo(original.getFirst());
        assertThat(result.getLast()).isEqualTo(original.getLast());
        assertThat(result.get(1).label()).isNotEqualTo(original.get(1).label());
        assertThat(result.get(1).attempt()).isEqualTo(2);
        assertThat(db.queryForList("SELECT status FROM backfill_attempt WHERE request_id=? AND unit_key=? ORDER BY attempt_no",
            String.class, op.id(), original.get(1).date())).containsExactly("FAILED", "SUCCEEDED");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM backfill_attempt WHERE request_id=?", Integer.class, op.id())).isEqualTo(4);
    }

    @Test void timeoutKeepsDatesInFlightAndOnlyConfirmedResultsAllowNextBatch() throws Exception {
        BackfillPreview preview = backfill("PROD", 3, 2);
        List<List<String>> submitted = new CopyOnWriteArrayList<>();
        AtomicInteger batches = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        doAnswer(call -> {
            submitted.add(List.copyOf(call.getArgument(0))); entered.countDown();
            if (batches.incrementAndGet() == 1)
                throw new JdbcDorisGateway.RemoteError(new SQLTimeoutException("Read timed out", "HYT00"));
            return call.callRealMethod();
        }).when(doris).writeBatch(anyList());
        doReturn(new DorisGateway.WriteResult("RUNNING", "remote outcome unknown", null, null))
            .when(doris).writeStatus(anyString(), anyString());

        Operation op = service.submitBackfill(new BackfillSubmit(preview.token(), true, UUID.randomUUID().toString()), ACTOR);
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        await().pollInterval(Duration.ofMillis(20)).atMost(WAIT).untilAsserted(() ->
            assertThat(steps(op.id())).extracting(BackfillStep::status).containsExactly("RUNNING", "RUNNING", "QUEUED"));
        service.operation(op.id(), true);
        service.runs(false);
        assertThat(store.operation(op.id()).status()).isEqualTo("RUNNING");
        assertThat(store.operation(op.id()).payload()).containsKey("pausedJobs");
        assertThat(doris.jobs().stream().filter(j -> j.id().equals(source.id())).findFirst().orElseThrow().status()).isEqualTo("PAUSED");
        assertThatThrownBy(() -> service.retry(op.id())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.submitBackfill(new BackfillSubmit(preview.token(), true, UUID.randomUUID().toString()), ACTOR))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("未完成操作");
        assertThat(submitted).hasSize(1);
        assertThat(submitted.getFirst()).containsExactlyElementsOf(preview.steps().subList(0, 2).stream().map(BackfillStep::sql).toList());
        verify(doris, never()).action(any(), eq("RESUME"));

        doReturn(new DorisGateway.WriteResult("SUCCEEDED", null, null, null)).when(doris).writeStatus(anyString(), anyString());
        service.operation(op.id(), true);
        finished(op.id(), "SUCCEEDED");
        await().pollInterval(Duration.ofMillis(20)).atMost(WAIT).untilAsserted(() ->
            assertThat(doris.jobs().stream().filter(j -> j.id().equals(source.id())).findFirst().orElseThrow().status()).isEqualTo("RUNNING"));
        assertThat(submitted).hasSize(2);
        assertThat(submitted.get(1)).containsExactly(preview.steps().getLast().sql());
        assertThat(steps(op.id())).extracting(BackfillStep::attempt).containsExactly(1, 1, 1);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM backfill_attempt WHERE request_id=?", Integer.class, op.id())).isEqualTo(3);
    }

    @Test void concurrentDuplicateBackfillCreatesOneRequestAndOneAttemptPerDate() throws Exception {
        BackfillPreview preview = backfill("TEST", 2, 2);
        BackfillPreview otherPreview = backfill("TEST", 2, 2);
        BackfillSubmit request = new BackfillSubmit(preview.token(), true, UUID.randomUUID().toString());
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("batch was not released");
            return call.callRealMethod();
        }).when(doris).writeBatch(anyList());
        Operation op = service.submitBackfill(request, ACTOR);
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            try (ExecutorService clients = Executors.newFixedThreadPool(4)) {
                List<Future<Operation>> responses = new ArrayList<>();
                for (int i = 0; i < 4; i++) responses.add(clients.submit(() -> service.submitBackfill(request, ACTOR)));
                for (Future<Operation> response : responses) assertThat(response.get(3, TimeUnit.SECONDS).id()).isEqualTo(op.id());
            }
            assertThatThrownBy(() -> service.submitBackfill(new BackfillSubmit(otherPreview.token(), true, request.requestKey()), ACTOR))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("标识");
            assertThat(db.queryForObject("SELECT COUNT(*) FROM backfill_request WHERE request_id=?", Integer.class, op.id())).isEqualTo(1);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM backfill_attempt WHERE request_id=?", Integer.class, op.id())).isEqualTo(2);
        } finally {
            release.countDown();
        }
        finished(op.id(), "SUCCEEDED");
        assertThat(service.submitBackfill(request, ACTOR).id()).isEqualTo(op.id());
        verify(doris, times(1)).writeBatch(anyList());
    }

    @Test void publishIdleFailureRestoresOldSchedule() {
        Candidate candidate=candidate();
        doReturn(List.of(Map.of("Status","RUNNING"))).when(doris).tasks(source.id());
        Operation op=service.publish(candidate.request(),ACTOR);finished(op.id(),"FAILED");
        assertThat(doris.jobs().stream().filter(j->j.id().equals(source.id())).findFirst().orElseThrow().status()).isEqualTo("RUNNING");
        verify(doris).action(any(),eq("RESUME"));verify(doris,never()).action(any(),eq("DROP"));
        assertThat(store.job(job.id()).version()).isEqualTo(job.version());
    }
    @Test void failedPublishResumeIsPersistedAndRetriedInBackground() {
        Candidate candidate=candidate();
        doReturn(List.of(Map.of("Status","RUNNING"))).when(doris).tasks(source.id());
        doThrow(disconnected()).when(doris).action(any(),eq("RESUME"));
        Operation op=service.publish(candidate.request(),ACTOR);finished(op.id(),"PENDING_CONFIRMATION");
        assertThat(store.operation(op.id()).payload()).containsKeys("publishPausedJob","resumeError");
        doCallRealMethod().when(doris).action(any(),eq("RESUME"));
        await().atMost(WAIT).untilAsserted(()->{service.refreshBackgroundOperations();assertThat(store.operation(op.id()).status()).isEqualTo("FAILED");});
        assertThat(store.operation(op.id()).payload()).doesNotContainKeys("publishPausedJob","resumeError");
        assertThat(doris.jobs().stream().filter(j->j.id().equals(source.id())).findFirst().orElseThrow().status()).isEqualTo("RUNNING");
    }
    @Test void originallyPausedScheduleIsNotResumedAfterPublishFailure() {
        Candidate candidate=candidate();doris.action(source,"PAUSE");clearInvocations(doris);
        doReturn(List.of(Map.of("Status","RUNNING"))).when(doris).tasks(source.id());
        Operation op=service.publish(candidate.request(),ACTOR);finished(op.id(),"FAILED");
        verify(doris,never()).action(any(),eq("RESUME"));
    }
    @Test void backgroundCompletesUnknownBackfillWithoutPageRequests() {
        var preview=backfill("PROD",2,1);
        doReturn(List.of(new DorisGateway.WriteResult("RUNNING",null,null,null))).when(doris).writeBatch(anyList());
        Operation op=service.submitBackfill(new BackfillSubmit(preview.token(),true,UUID.randomUUID().toString()),ACTOR);
        await().atMost(WAIT).untilAsserted(()->verify(doris).writeBatch(anyList()));
        doReturn(new DorisGateway.WriteResult("SUCCEEDED",null,null,null)).when(doris).writeStatus(anyString(),anyString());
        doReturn(List.of(new DorisGateway.WriteResult("SUCCEEDED",null,null,null))).when(doris).writeBatch(anyList());
        await().atMost(WAIT).untilAsserted(()->{service.refreshBackgroundOperations();assertThat(store.operation(op.id()).status()).isEqualTo("SUCCEEDED");});
        assertThat(steps(op.id())).allMatch(x->x.status().equals("SUCCEEDED"));
        verify(doris,times(2)).writeBatch(anyList());
        assertThat(doris.jobs().stream().filter(j->j.id().equals(source.id())).findFirst().orElseThrow().status()).isEqualTo("RUNNING");
    }
}
