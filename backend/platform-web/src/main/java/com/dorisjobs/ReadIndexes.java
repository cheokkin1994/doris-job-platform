package com.dorisjobs;

import java.util.*;
import java.sql.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
/** Add missing read indexes once at startup, retaining existing tables and data. */
@Component
public class ReadIndexes {
 private final JdbcTemplate db;
 public ReadIndexes(JdbcTemplate db){this.db=db;}
 @EventListener(ApplicationReadyEvent.class) public void ensureIndexes(){
  if (Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)
          c -> c.getMetaData().getDatabaseProductName().equals("H2")))) ensureDemoIndexes();
  repairSnapshotTimes();
 }
 private void ensureDemoIndexes(){
  Map<String,String[]> indexes=Map.of(
   "ix_operation_owner",new String[]{"operation_request","platform_job_id,status,created_at,request_id"},
   "ix_job_created",new String[]{"job_definition","created_at,job_id"},
   "ix_version_history",new String[]{"job_version","job_id,created_at,version_id"},
   "ix_operation_type_time",new String[]{"operation_request","operation_type,created_at,request_id"},
   "ix_operation_status_type",new String[]{"operation_request","status,operation_type,created_at,request_id"},
   "ix_task_created",new String[]{"doris_task_snapshot","native_created_at,doris_job_id,doris_task_id"},
   "ix_task_status_time",new String[]{"doris_task_snapshot","native_status,native_created_at,doris_job_id"},
   "ix_binding_version",new String[]{"doris_job_binding","version_id"},
   "ix_operation_finished",new String[]{"operation_request","operation_type,finished_at,created_at,request_id"},
   "ix_task_finished",new String[]{"doris_task_snapshot","native_finished_at,native_created_at,doris_job_id,doris_task_id"});
  for(var entry:indexes.entrySet()){
   boolean exists=Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->{try(ResultSet rs=c.getMetaData().getIndexInfo(c.getCatalog(),null,entry.getValue()[0],false,false)){while(rs.next())if(entry.getKey().equalsIgnoreCase(rs.getString("INDEX_NAME")))return true;return false;}}));
   if(!exists)db.execute("CREATE INDEX "+entry.getKey()+" ON "+entry.getValue()[0]+" ("+entry.getValue()[1]+")");
  }
  // Upgrade existing installations: retain the newest result per day before enforcing uniqueness.
  boolean dailyUnique=Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->{
   Map<String,List<String>> columns=new HashMap<>();
   try(ResultSet rs=c.getMetaData().getIndexInfo(c.getCatalog(),null,"daily_overview_snapshot",true,false)){
    while(rs.next()){String name=rs.getString("INDEX_NAME"),column=rs.getString("COLUMN_NAME");if(name!=null&&column!=null)columns.computeIfAbsent(name,k->new ArrayList<>()).add(column.toLowerCase(Locale.ROOT));}
   }
   return columns.values().stream().anyMatch(value->value.equals(List.of("business_date")));
  }));
  if(!dailyUnique){
   var transactions=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(Objects.requireNonNull(db.getDataSource())));
   for(;;){var days=db.query("SELECT business_date FROM daily_overview_snapshot GROUP BY business_date HAVING COUNT(*)>1 LIMIT 100",(r,n)->r.getObject(1,java.time.LocalDate.class));if(days.isEmpty())break;
    for(var day:days)transactions.execute(status->{Long keep=db.queryForObject("SELECT snapshot_id FROM daily_overview_snapshot WHERE business_date=? ORDER BY captured_at DESC,snapshot_id DESC LIMIT 1",Long.class,day);
     db.update("DELETE FROM overview_job_detail WHERE snapshot_id IN (SELECT snapshot_id FROM daily_overview_snapshot WHERE business_date=? AND snapshot_id<>?)",day,keep);
     db.update("DELETE FROM daily_overview_snapshot WHERE business_date=? AND snapshot_id<>?",day,keep);return null;});
   }
   db.execute("CREATE UNIQUE INDEX uq_daily_overview_date ON daily_overview_snapshot(business_date)");
  }
 }
 private void repairSnapshotTimes(){
  // One-time bounded repair of old snapshots that predate normalized time columns.
  long job=0,task=0;
  for(;;){var rows=db.queryForList("SELECT doris_job_id,doris_task_id,native_fields FROM doris_task_snapshot WHERE cluster_id='default' AND native_created_at IS NULL AND (doris_job_id>? OR (doris_job_id=? AND doris_task_id>?)) ORDER BY doris_job_id,doris_task_id LIMIT 100",job,job,task);if(rows.isEmpty())break;
   for(var row:rows){job=((Number)row.get("doris_job_id")).longValue();task=((Number)row.get("doris_task_id")).longValue();try{
    var fields=new com.fasterxml.jackson.databind.ObjectMapper().readValue(Objects.toString(row.get("native_fields"),"{}"),new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});
    db.update("UPDATE doris_task_snapshot SET native_created_at=?,native_finished_at=? WHERE cluster_id='default' AND doris_job_id=? AND doris_task_id=?",PlatformStore.taskTimestamp(JdbcDorisGateway.field(fields,"CreateTime")),PlatformStore.taskTimestamp(JdbcDorisGateway.field(fields,"FinishTime")),job,task);
   }catch(com.fasterxml.jackson.core.JsonProcessingException e){org.slf4j.LoggerFactory.getLogger(getClass()).warn("无法解析 Task 快照时间，Job {} Task {}",job,task);}}
  }

 }
}
