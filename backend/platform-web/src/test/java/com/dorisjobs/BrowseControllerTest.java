package com.dorisjobs;

import com.dorisjobs.job.BatchBackfillService;
import com.dorisjobs.model.Models;
import com.dorisjobs.job.PlatformService;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:browse_${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","spring.profiles.active=demo"})
class BrowseControllerTest {
 @Autowired BrowseController browse;
 @Autowired BatchBackfillService batch;
 @Autowired PlatformService platform;
 @Autowired org.springframework.jdbc.core.JdbcTemplate db;
 @MockitoSpyBean PlatformStore store;
 @Test void listsUseSqlBoundsAndSummariesWithoutCallingFullStoreLists(){
   clearInvocations(store);
   var first=browse.jobs(1,1,"","","","ALL","",false,"","desc");
   assertThat(((List<?>)first.get("items"))).hasSizeLessThanOrEqualTo(1);
   for(String section:List.of("releases","runs","backfillRuns","audit")){
     var page=browse.records(1,1,section,"","","","","","","");
     assertThat((List<?>)page.get("items")).hasSizeLessThanOrEqualTo(1);
   }
   verify(store,never()).jobs();verify(store,never()).operations();
 }
 @Test void parameterBoundsAndFiltersAreAppliedBeforePaging(){
   assertThatThrownBy(()->browse.jobs(0,20,"","","","","",false,"","desc")).hasMessageContaining("分页");
   assertThatThrownBy(()->browse.jobs(1,101,"","","","","",false,"","desc")).hasMessageContaining("分页");
   assertThat((List<?>)browse.jobs(1,20,"no-such-job-' OR 1=1 --","","","ALL","",false,"","desc").get("items")).isEmpty();
   var page=browse.records(1,20,"runs","","","FAILED","","2026-11-01T00:00","2026-11-30T23:59","");
   assertThat(page).containsKey("total");
 }
 @Test void jobListShowsPendingManagementAndClearsCachedPauseAfterResume(){
   var job=store.currentJobs().stream().filter(j->j.version()>0&&j.status().equals("RUNNING")).findFirst().orElseThrow();
   var pending=store.begin(UUID.randomUUID().toString(),"test","PAUSE",new LinkedHashMap<>(Map.of("jobId",job.id(),"target",job.target())));
   try{
     assertThat(managementJobRow(job.id())).containsEntry("pendingAction",Map.of("id",pending.id(),"type","PAUSE","status","QUEUED"));
   }finally{store.updateOperation(pending.id(),"FAILED",null,pending.payload());}

   var pause=platform.action(job.id(),new Models.Action("PAUSE",null,UUID.randomUUID().toString()),"test");
   org.awaitility.Awaitility.await().untilAsserted(()->assertThat(store.operation(pause.id()).status()).isEqualTo("SUCCEEDED"));
   browse.reloadJobs(List.of(job.id()));
   assertThat(managementJobRow(job.id())).containsEntry("status","PAUSED").containsEntry("pendingAction",null);

   var resume=platform.action(job.id(),new Models.Action("RESUME",null,UUID.randomUUID().toString()),"test");
   org.awaitility.Awaitility.await().untilAsserted(()->assertThat(store.operation(resume.id()).status()).isEqualTo("SUCCEEDED"));
   assertThat(managementJobRow(job.id())).containsEntry("status","RUNNING").containsEntry("pendingAction",null);
 }
 private Map<String,Object> managementJobRow(String jobId){
   var page=browse.jobs(1,20,jobId,"","","ALL","",false,"","desc");
   var rows=(List<Map<String,Object>>)page.get("items");
   return rows.stream().filter(row->jobId.equals(row.get("id"))).findFirst().orElseThrow();
 }
 @Test void secondPageIsDisjointAndSqlSearchIncludesRowsBeyondFirstPage(){
   String prefix="page-test-"+UUID.randomUUID();
   try{
     for(int i=0;i<25;i++)db.update("INSERT INTO job_definition(job_name,owner_id) VALUES(?,?)",prefix+String.format("%02d",i),"test");
     var first=browse.jobs(1,20,prefix,"","","ALL","",false,"","desc");var second=browse.jobs(2,20,prefix,"","","ALL","",false,"","desc");
     assertThat(((Number)first.get("total")).longValue()).isEqualTo(25);
     var one=(List<Map<String,Object>>)first.get("items");var two=(List<Map<String,Object>>)second.get("items");
     assertThat(one).hasSize(20);assertThat(two).hasSize(5);assertThat(one.stream().map(row->row.get("id")).toList()).doesNotContainAnyElementsOf(two.stream().map(row->row.get("id")).toList());
     assertThat((List<?>)browse.jobs(1,20,prefix+"00","","","ALL","",false,"","desc").get("items")).hasSize(1);
   }finally{db.update("DELETE FROM job_definition WHERE owner_id='test' AND job_name LIKE ?",prefix+"%");}
 }
 @Test void overviewMetadataDoesNotReturnWholeJobArrayAndDetailsArePaged(){
   var rows=new ArrayList<Map<String,Object>>();for(int i=0;i<25;i++)rows.add(Map.of("jobId","job-"+i,"name","overview-"+i,"target","dws.table"+i,"latestStatus",i==0?"FAILED":"SUCCESS","hasTodayData",true));
   var snapshot=new LinkedHashMap<String,Object>();snapshot.put("date","2026-11-30");snapshot.put("capturedAt","2026-11-30T00:00:00Z");snapshot.put("totals",Map.of("totalJobs",25));snapshot.put("jobs",rows);snapshot.put("warnings",List.of());
   String id=store.saveOverview(snapshot).get("id").toString();
   assertThat(browse.overviewMeta(id)).doesNotContainKey("jobs").containsKey("capturedAt");
   assertThat((List<?>)browse.overviewRows(id,1,"","","").get("items")).hasSize(20);
   assertThat((List<?>)browse.overviewRows(id,2,"","","").get("items")).hasSize(5);
   assertThat((List<?>)browse.overviewRows(id,1,"","FAILED","").get("items")).hasSize(1);
 }

 @Test void largeBackfillPreviewAndDateDetailsAreLoadedIndependently(){
   var job=store.currentJobs().stream().filter(j->j.version()>0&&!j.status().equals("DELETED")).findFirst().orElseThrow();
   var end=java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));var start=end.minusDays(24);
   var definition=new com.dorisjobs.model.Models.Backfill(job.id(),job.version(),"TEST","BATCH","SINGLE_DAY",start,end,batch.template(job.id(),job.version()).get("sql"),5);
   var preview=batch.preview(new com.dorisjobs.model.Models.BatchBackfill(List.of(definition)),"test");assertThat(preview.issues()).isEmpty();
   var compact=batch.compact(preview);var entry=(Map<String,Object>)((List<?>)compact.get("jobs")).getFirst();var steps=(List<Map<String,Object>>)entry.get("steps");
   assertThat(steps).hasSize(25);assertThat(steps.get(0).get("sql").toString()).isNotBlank();assertThat(steps.get(24).get("sql")).isEqualTo("");
   assertThatThrownBy(()->batch.previewStep(preview.token(),"someone-else",job.id(),start.toString())).hasMessageContaining("预览");
   assertThat(batch.previewStep(preview.token(),"test",job.id(),end.toString())).containsKey("step");
   var op=batch.submit(new com.dorisjobs.model.Models.BatchBackfillSubmit(preview.token(),true,UUID.randomUUID().toString()),"test").getFirst();
   org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(()->assertThat(store.operation(op.id()).status()).isEqualTo("SUCCEEDED"));
   assertThat(store.operationWithoutDates(op.id()).payload()).doesNotContainKey("steps");
   assertThat((List<?>)browse.backfillDates(op.id(),1,"","").get("items")).hasSize(20);
   assertThat((List<?>)browse.backfillDates(op.id(),2,"","").get("items")).hasSize(5);
   assertThat((List<?>)browse.backfillDates(op.id(),1,"FAILED","").get("items")).isEmpty();
   assertThat((List<?>)browse.backfillDates(op.id(),1,"",start.toString()).get("items")).hasSize(1);
 }

}
