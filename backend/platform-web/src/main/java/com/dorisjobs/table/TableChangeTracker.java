package com.dorisjobs.table;

import com.dorisjobs.JdbcDorisGateway;
import com.dorisjobs.sql.SqlPolicy;

import java.time.Instant;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import static com.dorisjobs.JdbcDorisGateway.field;
import static com.dorisjobs.sql.SqlPolicy.require;

@Component
@ConditionalOnProperty(name="platform.mode", havingValue="prod")
class TableChangeTracker {
    private static final Logger LOG = LoggerFactory.getLogger(TableChangeTracker.class);
    private final JdbcDorisGateway doris;
    private final JdbcTemplate db;
    private final SqlPolicy policy;

    TableChangeTracker(JdbcDorisGateway doris, JdbcTemplate db, SqlPolicy policy) {
        this.doris = doris;
        this.db = db;
        this.policy = policy;
    }

    private record Pending(String id, String target, long previous, Long job, Instant created) {}

    List<Map<String,Object>> jobs(String target) {
        policy.table(target);
        String[] parts = target.split("[.]");
        return doris.rows("SHOW ALTER TABLE COLUMN FROM "+policy.identifier(parts[0])+
                " WHERE TableName = '"+parts[1]+"' ORDER BY CreateTime DESC LIMIT 100",false);
    }

    private static long jobId(Map<String,Object> job) {
        return Long.parseLong(field(job,"JobId"));
    }

    long beforeSubmit(String target) {
        var jobs = jobs(target);
        require(jobs.stream().allMatch(j -> Set.of("FINISHED","CANCELLED","FAILED").contains(field(j,"State"))),
                "Doris 尚有字段变更执行中，请稍后再提交");
        return jobs.stream().mapToLong(TableChangeTracker::jobId).max().orElse(0);
    }

    // Polling only observes Doris. Never resubmit a DDL after a restart or a timeout.
    @Scheduled(fixedDelay=5000, initialDelay=5000)
    void reconcile() {
        var pending = db.query("""
                SELECT change_id,target_name,previous_job,doris_job_id,created_at
                FROM table_change WHERE state='RUNNING' AND previous_job IS NOT NULL
                ORDER BY created_at
                """,(rs,i)->new Pending(rs.getString(1),rs.getString(2),rs.getLong(3),
                        rs.getObject(4,Long.class),rs.getTimestamp(5).toInstant()));
        for (var change : pending) {
            try {
                reconcile(change);
            } catch (RuntimeException ex) {
                LOG.warn("读取 Doris 变更进度失败 {}",change.id(),ex);
                if (change.created().isBefore(Instant.now().minusSeconds(3600)))
                    update(change,change.job(),"CHECK_REQUIRED","","持续无法读取 Doris 任务，请人工核对");
            }
        }
        db.update("""
                UPDATE table_change SET state='CHECK_REQUIRED',detail='提交结果未记录，请核对 Doris'
                WHERE state='SUBMITTING' AND created_at < ?
                """,java.sql.Timestamp.from(Instant.now().minusSeconds(600)));
    }

    private void reconcile(Pending change) {
        var matches = jobs(change.target()).stream().filter(j -> change.job()==null
                ? jobId(j)>change.previous() : jobId(j)==change.job()).toList();
        if (matches.isEmpty()) {
            if (change.created().isBefore(Instant.now().minusSeconds(120)))
                update(change,change.job(),"CHECK_REQUIRED","","未找到对应的 Doris 任务，请核对表结构");
            return;
        }
        if (matches.stream().mapToLong(TableChangeTracker::jobId).distinct().count()>1) {
            update(change,null,"CHECK_REQUIRED","","检测到多个新任务，请核对 Doris 记录");
            return;
        }
        var job = matches.getFirst();
        String state = switch (field(job,"State")) {
            case "FINISHED" -> "SUCCEEDED";
            case "FAILED","CANCELLED" -> "FAILED";
            default -> "RUNNING";
        };
        update(change,jobId(job),state,field(job,"Progress"),field(job,"Msg"));
    }

    private void update(Pending change, Long job, String state, String progress, String message) {
        db.update("""
                UPDATE table_change SET doris_job_id=?,state=?,progress=?,detail=?
                WHERE change_id=? AND state='RUNNING'
                """,job,state,progress,message,change.id());
    }
}
