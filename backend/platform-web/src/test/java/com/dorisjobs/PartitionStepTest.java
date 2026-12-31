package com.dorisjobs;

import com.dorisjobs.doris.DorisGateway;
import com.dorisjobs.job.PlatformService;

import static com.dorisjobs.model.Models.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.awaitility.Awaitility.await;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:partition_steps;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "spring.profiles.active=demo"})
class PartitionStepTest {
    @Autowired PlatformStore store;
    @Autowired PlatformService service;
    @Autowired JdbcTemplate db;
    @MockitoSpyBean DemoDorisGateway doris;

    BackfillPreview preview(int days){
        Job job=store.jobs().getFirst();Draft source=job.versions().getFirst().definition();
        LocalDate end=LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(1);
        return service.preview(new Backfill(job.id(),job.version(),"TEST","BATCH","SINGLE_DAY",end.minusDays(days-1),end,
            source.computeSql().replace("DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY)","${dt}"),2));
    }
    void missingPartitions(AtomicInteger failures){
        Set<LocalDate> created=ConcurrentHashMap.newKeySet();
        doAnswer(call->{String target=call.getArgument(0),col=call.getArgument(1);LocalDate day=call.getArgument(2);
            String name=doris.partition(target,col,day);
            return new DorisGateway.PartitionPlan(name,created.contains(day)?null:"ALTER TABLE "+target+" ADD PARTITION "+name);
        }).when(doris).planPartition(anyString(),anyString(),any(LocalDate.class));
        doAnswer(call->{LocalDate day=call.getArgument(2);
            if(failures.getAndDecrement()>0)throw new JdbcDorisGateway.RemoteError(new SQLException("create partition denied","42000",1105));
            created.add(day);return doris.partition(call.getArgument(0),call.getArgument(1),day);
        }).when(doris).ensurePartition(anyString(),anyString(),any(LocalDate.class));
    }
    Operation submit(BackfillPreview preview){return service.submitBackfill(new BackfillSubmit(preview.token(),true,UUID.randomUUID().toString()),"test");}
    void finished(String id,String status){await().atMost(Duration.ofSeconds(10)).untilAsserted(()->assertThat(store.operation(id).status()).isEqualTo(status));}

    @Test void eachDayHasOneStepUpdatedFromRunningToSuccessAndPreviewDoesNotWrite(){
        missingPartitions(new AtomicInteger());BackfillPreview preview=preview(3);
        assertThat(preview.partitionCreates()).hasSize(3);
        verify(doris,never()).ensurePartition(anyString(),anyString(),any(LocalDate.class));verify(doris,never()).writeBatch(anyList());
        String id=submit(preview).id();finished(id,"SUCCEEDED");
        var rows=db.queryForList("SELECT step_code,attempt_no,status,submitted_at,finished_at FROM operation_step WHERE request_id=? ORDER BY step_code",id);
        assertThat(rows).hasSize(3);
        assertThat(rows.stream().map(r->r.get("step_code")).distinct()).hasSize(3);
        for(var row:rows){assertThat(row.get("status")).isEqualTo("SUCCEEDED");assertThat(row.get("submitted_at")).isNotNull();assertThat(row.get("finished_at")).isNotNull();}
        assertThat(db.queryForObject("SELECT COUNT(*) FROM operation_step WHERE request_id=? AND attempt_no=1",Integer.class,id)).isEqualTo(3);
        verify(doris,times(2)).writeBatch(anyList());
    }
    @Test void failedCreationAndItsRetryKeepSeparateAttemptHistory(){
        missingPartitions(new AtomicInteger(1));BackfillPreview preview=preview(1);
        String id=submit(preview).id();finished(id,"FAILED");verify(doris,never()).writeBatch(anyList());
        assertThat(store.steps(id)).singleElement().satisfies(row->{assertThat(row.get("status")).isEqualTo("FAILED");assertThat(row.get("error_message")).asString().contains("create partition denied");});
        await().atMost(Duration.ofSeconds(5)).untilAsserted(()->{
            // The worker must finish its bookkeeping before accepting a retry.
            assertThat(store.operation(id).payload().get("summaryStatus")).isEqualTo("FAILED");
        });
        service.retry(id,new BackfillRetry(List.of(LocalDate.parse(preview.steps().getFirst().date()))));finished(id,"SUCCEEDED");
        var rows=db.queryForList("SELECT attempt_no,status FROM operation_step WHERE request_id=? ORDER BY attempt_no",id);
        assertThat(rows).hasSize(2);assertThat(rows.get(0).get("status")).isEqualTo("FAILED");assertThat(rows.get(1).get("status")).isEqualTo("SUCCEEDED");
        assertThat(rows.get(1).get("attempt_no")).isEqualTo(2);verify(doris,times(1)).writeBatch(anyList());
    }
    @Test void replayingOneStepIsIdempotentUnderTheProductionUniqueConstraint(){
        Operation op=store.begin(UUID.randomUUID().toString(),"test","TEST",Map.of());
        try{
            store.step(op.id(),"CREATE_PARTITION_20261101",1,"ALTER TABLE test","RUNNING",null);
            store.step(op.id(),"CREATE_PARTITION_20261101",1,null,"SUCCEEDED",null);
            store.step(op.id(),"CREATE_PARTITION_20261101",1,null,"SUCCEEDED",null);
            var rows=store.steps(op.id());assertThat(rows).hasSize(1);assertThat(rows.getFirst().get("status")).isEqualTo("SUCCEEDED");
            assertThat(rows.getFirst().get("sql_snapshot")).isEqualTo("ALTER TABLE test");
            assertThatThrownBy(()->db.update("INSERT INTO operation_step(request_id,step_code,attempt_no,status) VALUES(?,?,1,'RUNNING')",op.id(),"CREATE_PARTITION_20261101"))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        }finally{store.updateOperation(op.id(),"SUCCEEDED",null,op.payload());}
    }
}
