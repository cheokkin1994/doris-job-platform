package com.dorisjobs;

import com.dorisjobs.job.BatchBackfillService;
import com.dorisjobs.job.PlatformService;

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

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:test_table_${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","spring.profiles.active=demo"})
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class TestTableBackfillTest {
    @Autowired PlatformService platform;
    @Autowired BatchBackfillService batch;
    @Autowired PlatformStore store;
    @MockitoSpyBean DemoDorisGateway doris;
    Job job(){
        Job original=store.jobs().getFirst();Draft d=original.versions().getFirst().definition();
        var validation=platform.validate(new Draft(null,0,"test clone","dws_test.daily_summary",d.dateColumn(),"TEMPLATE",d.computeSql(),"",new Schedule("EVERY",1,"DAY",null,null,null),List.of(),"",null),"test");
        Version v=store.version(validation.versionId());store.activate(v,doris.create(v.nativeName(),v.ddl(),v.definition().target()),List.of(),"");return store.job(validation.jobId());
    }
    Backfill definition(Job job){LocalDate day=LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(1);return new Backfill(job.id(),job.version(),"TEST","DAILY","SINGLE_DAY",day,day,batch.template(job.id(),job.version()).get("sql"),1);}
    @Test void missingTestTableIsOnlyCreatedAfterConfirmationAndCanBeReused(){
        Job job=job();clearInvocations(doris);var preview=platform.preview(definition(job));
        assertThat(preview.target()).isEqualTo("dws_test_test.daily_summary");assertThat(preview.tableCreates()).hasSize(2);
        assertThat(preview.tableCreates().get(1)).contains("LIKE `dws_test`.`daily_summary`");
        verify(doris,never()).write(anyString());verify(doris,never()).writeBatch(anyList());
        assertThatThrownBy(()->platform.submitBackfill(new BackfillSubmit(preview.token(),false,UUID.randomUUID().toString()),"test")).hasMessageContaining("确认");
        var op=platform.submitBackfill(new BackfillSubmit(preview.token(),true,UUID.randomUUID().toString()),"test");
        await().atMost(Duration.ofSeconds(8)).untilAsserted(()->assertThat(store.operation(op.id()).status()).isEqualTo("SUCCEEDED"));
        assertThat(doris.query("check","SELECT * FROM dws_test_test.daily_summary").rows()).isNotEmpty();
        assertThat(doris.query("source","SELECT * FROM dws_test.daily_summary").rows()).isEmpty();
        var next=platform.preview(definition(job));assertThat(next.tableCreates()).isEmpty();
        verify(doris,never()).action(any(),anyString());
    }
    @Test void createFailureIsVisibleAndPreventsAnyBackfillWrite(){
        Job job=job();var preview=platform.preview(definition(job));
        doThrow(new IllegalStateException("CREATE denied on test database")).when(doris).write(startsWith("CREATE TABLE"));
        var op=platform.submitBackfill(new BackfillSubmit(preview.token(),true,UUID.randomUUID().toString()),"test");
        await().atMost(Duration.ofSeconds(8)).untilAsserted(()->assertThat(store.operation(op.id()).status()).isEqualTo("FAILED"));
        assertThat(store.operation(op.id()).payload().get("steps").toString()).contains("CREATE denied");verify(doris,never()).writeBatch(anyList());
        assertThat(doris.tables()).noneMatch(t->t.name().equals(preview.target()));
    }
}
