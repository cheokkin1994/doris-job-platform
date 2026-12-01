package com.dorisjobs;
import static com.dorisjobs.Models.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:overview_${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","spring.profiles.active=demo"})
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class DailyOverviewTest {
    @Autowired DailyOverviewService overview;
    @MockitoSpyBean PlatformStore store;
    @Autowired PlatformService platform;
    @Autowired SqlPolicy policy;
    @Autowired org.springframework.jdbc.core.JdbcTemplate db;
    @Autowired ReadIndexes indexes;
    @MockitoSpyBean DemoDorisGateway doris;
    Job second(){
        Draft source=store.jobs().getFirst().versions().getFirst().definition();
        var validation=platform.validate(new Draft(null,0,"second","dws_test.daily_summary",source.dateColumn(),"TEMPLATE",source.computeSql(),"",new Schedule("EVERY",1,"DAY",null,null,null),List.of(),"",null),"test");
        var v=store.version(validation.versionId());store.activate(v,doris.create(v.nativeName(),v.ddl()),List.of(),"");return store.job(validation.jobId());
    }
    @SuppressWarnings("unchecked") Map<String,Object> totals(Map<String,Object> snapshot){return (Map<String,Object>)snapshot.get("totals");}
    @Test void jobSuccessAndActualTableDataAreIndependentAndBackfillDoesNotCount(){
        Job first=store.jobs().getFirst(),second=second();LocalDate day=LocalDate.now(ZoneId.of("Asia/Shanghai"));
        List<Map<String,Object>> tasks=new ArrayList<>();
        for(int i=0;i<100;i++)tasks.add(Map.of("JobId",first.nativeId(),"TaskId",""+(1000+i),"Status","SUCCESS","CreateTime",day.minusDays(1)+"T15:00:00Z","FinishTime",day+"T01:00:00+08:00"));
        doReturn(tasks).when(doris).tasks(first.nativeId());
        doReturn(new DorisGateway.TableOutput(first.target(),"today","latest",false,null)).when(doris).tableOutput(eq(first.target()),anyString(),eq(day));
        doReturn(new DorisGateway.TableOutput(second.target(),"today","latest",true,null)).when(doris).tableOutput(eq(second.target()),anyString(),eq(day));
        var op=store.begin(UUID.randomUUID().toString(),"test","BACKFILL",Map.of("jobId",second.id(),"target",second.target()));store.updateOperation(op.id(),"SUCCEEDED",null,op.payload());
        Map<String,Object> result=overview.capture(),total=totals(result);
        assertThat(total.get("successJobs")).isEqualTo(1);assertThat(total).doesNotContainKey("producedJobs");assertThat(total.get("targetTables")).isEqualTo(2);assertThat(total.get("tablesWithTodayData")).isEqualTo(1L);
        assertThat(store.overviewHistory(day)).hasSize(1);assertThat(totals(store.overviewHistory(day).getFirst()).get("successJobs")).isEqualTo(1);
        verify(doris,never()).write(anyString());verify(doris,never()).writeBatch(anyList());
    }
    @Test void manualSuccessCountsOnceAndDailyResultIsReplaced(){
        Job job=store.jobs().getFirst();LocalDate day=LocalDate.now(ZoneId.of("Asia/Shanghai"));
        for(String type:List.of("MANUAL_RUN","TASK_RETRY")){var op=store.begin(UUID.randomUUID().toString(),"test",type,Map.of("jobId",job.id(),"target",job.target()));store.updateOperation(op.id(),"SUCCEEDED",null,op.payload());}
        doReturn(new DorisGateway.TableOutput(job.target(),"today","today",true,null)).when(doris).tableOutput(anyString(),anyString(),eq(day));
        var first=overview.capture();assertThat(totals(first).get("successJobs")).isEqualTo(1);assertThat(totals(first)).doesNotContainKey("producedJobs");
        doThrow(new IllegalStateException("metadata unavailable")).when(doris).tableOutput(anyString(),anyString(),eq(day));
        var second=overview.capture();assertThat(totals(second).get("unknownTables")).isEqualTo(1L);assertThat(totals(second).get("tablesWithTodayData")).isEqualTo(0L);
        assertThat(second.get("id")).isEqualTo(first.get("id"));
        assertThat(store.overviewHistory(day)).hasSize(1);
        assertThat(totals(store.overviewHistory(day).getFirst()).get("tablesWithTodayData")).isEqualTo(0);
        assertThat(db.queryForList("SELECT row_json FROM overview_job_detail WHERE snapshot_id=?",first.get("id"))).hasSize(1);
        var row=store.object(db.queryForObject("SELECT row_json FROM overview_job_detail WHERE snapshot_id=?",String.class,first.get("id")));
        assertThat(row.get("hasTodayData")).isNull();
    }
    @Test void eachBusinessDateKeepsItsOwnLatestResult(){
        var yesterday=LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(1);
        var old=store.saveOverview(Map.of("date",yesterday.toString(),"totals",Map.of("successJobs",1),"jobs",List.of()));
        var latest=store.saveOverview(Map.of("date",yesterday.toString(),"totals",Map.of("successJobs",2),"jobs",List.of()));
        overview.capture();
        assertThat(latest.get("id")).isEqualTo(old.get("id"));
        assertThat(store.overviewHistory(yesterday)).hasSize(1);
        assertThat(totals(store.overviewHistory(yesterday).getFirst()).get("successJobs")).isEqualTo(2);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM daily_overview_snapshot",Long.class)).isEqualTo(2L);
    }
    @Test void upgradeKeepsNewestDailyResultAndRemovesObsoleteDetails(){
        var day=LocalDate.now(ZoneId.of("Asia/Shanghai"));
        var old=store.saveOverview(Map.of("date",day.toString(),"jobs",List.of(Map.of("jobId","old","name","old"))));
        db.execute("ALTER TABLE daily_overview_snapshot DROP CONSTRAINT uq_daily_overview_date");
        db.execute("DROP INDEX IF EXISTS uq_daily_overview_date");
        db.update("INSERT INTO daily_overview_snapshot(business_date,captured_at,snapshot_json) VALUES(?,?,?)",day,"2099-01-01 00:00:00",store.json(Map.of("date",day.toString(),"totals",Map.of("successJobs",9),"jobs",List.of())));
        indexes.ensureIndexes();indexes.ensureIndexes();
        assertThat(store.overviewHistory(day)).hasSize(1);
        assertThat(totals(store.overviewHistory(day).getFirst()).get("successJobs")).isEqualTo(9);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM overview_job_detail WHERE snapshot_id=?",Long.class,old.get("id"))).isZero();
        assertThatThrownBy(()->db.update("INSERT INTO daily_overview_snapshot(business_date,snapshot_json) VALUES(?,?)",day,"{}"))
            .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
    }
    @Test void twoJobsReferringToOneTableCountOnlyOneTargetTable(){
        Job original=store.jobs().getFirst();Job alias=new Job("duplicate-reference",original.name()+" copy",original.target(),original.status(),original.version(),original.nativeName(),original.nativeId(),original.createdAt(),original.tags(),original.versions());
        doReturn(List.of(original,alias)).when(store).overviewJobs();
        doReturn(new DorisGateway.TableOutput(original.target(),"today","today",true,null)).when(doris).tableOutput(anyString(),anyString(),any(LocalDate.class));
        var total=totals(overview.capture());assertThat(total.get("publishedJobs")).isEqualTo(2);assertThat(total.get("targetTables")).isEqualTo(1);assertThat(total.get("tablesWithTodayData")).isEqualTo(1L);assertThat(total.get("successJobs")).isEqualTo(0);
        verify(doris,times(1)).tableOutput(eq(original.target()),anyString(),any(LocalDate.class));
    }

}
