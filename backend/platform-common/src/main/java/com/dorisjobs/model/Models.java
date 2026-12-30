package com.dorisjobs.model;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

public final class Models {
    /** 禁止实例化数据模型容器。 */
    private Models() {}
    public record Schedule(String type, Integer interval, String unit, String at, String starts, String ends) {}
    public record Draft(String jobId, int baseVersion, String name, String target, String dateColumn,
                        String mode, String computeSql, String nativeSql, Schedule schedule,
                        List<String> tagIds, String publishNote, Integer rollbackFrom, String description) {
        public Draft(String jobId,int baseVersion,String name,String target,String dateColumn,String mode,String computeSql,String nativeSql,Schedule schedule,List<String> tagIds,String publishNote,Integer rollbackFrom) {
            this(jobId,baseVersion,name,target,dateColumn,mode,computeSql,nativeSql,schedule,tagIds,publishNote,rollbackFrom,null);
        }
        /** 未填写业务日期字段时使用 dt。 */
        public Draft { if(dateColumn==null||dateColumn.isBlank())dateColumn="dt"; }
    }
    public enum TagScope { COMMON, JOB, METRIC }
    public record Tag(String id, String name, boolean enabled, TagScope scope) {
        public Tag { if (scope == null) scope = TagScope.COMMON; }
    }
    public record TagInfo(String id, String name, boolean enabled, TagScope scope, long jobCount, long metricCount) {}
    public record QueryResult(List<String> columns, List<List<Object>> rows, long elapsedMs, boolean truncated,
                              String executedAt, boolean demo) {}
    public record TableInfo(String name, List<String> columns) {}
    // number=0 denotes a validation draft; a positive number is allocated only at publication.
    public record Version(String id, int number, Draft definition, String ddl, String nativeName,
                          String nativeId, String publishedAt, List<Tag> tags) {}
    public record Job(String id, String name, String target, String status, int version, String nativeName,
                      String nativeId, String createdAt, List<Tag> tags, List<Version> versions, String description) {
        public Job(String id,String name,String target,String status,int version,String nativeName,String nativeId,String createdAt,List<Tag> tags,List<Version> versions) {
            this(id,name,target,status,version,nativeName,nativeId,createdAt,tags,versions,"");
        }
    }
    public record Validation(String versionId, String jobId, String token, Draft definition, String ddl) {}
    public record Publish(String versionId, String token, String queryId, boolean confirmed, String publishNote,
                          List<String> tagIds, String requestKey) {}
    public record ManualRunPreview(String token,String jobId,String name,String versionId,int version,String target,String label,String sql,String expiresAt) {}
    public record ManualRunSubmit(String token,boolean confirmed,String requestKey) {}
    public record JobDescription(int baseVersion, String description, String requestKey) {}
    public record JobTags(int baseVersion, List<String> tagIds, String requestKey) {}
    public record Action(String action, String confirmName, String requestKey) {}
    public record Backfill(String jobId, int version, String environment, String mode, String templateMode,
                           LocalDate start, LocalDate end, String sql, Integer batchSize) {}
    public record BackfillStep(String date, String partition, String label, String sql, String status,
                               int attempt, String error, Integer errorCode, String sqlState, String finishedAt) {}
    public record BackfillPreview(String token, Backfill definition, String target, List<BackfillStep> steps,
                                  Map<String,String> partitionCreates, List<String> tableCreates) {
        /** 为不提供测试建表计划的调用补齐空列表，兼容仅分区预览的构造方式。 */
        public BackfillPreview(String token, Backfill definition, String target, List<BackfillStep> steps, Map<String,String> partitionCreates) {
            this(token,definition,target,steps,partitionCreates,List.of());
        }
        /** 为不提供测试建表计划的调用补齐空列表，兼容仅分区预览的构造方式。 */
        public BackfillPreview(String token, Backfill definition, String target, List<BackfillStep> steps) {
            this(token,definition,target,steps,Map.of());
        }
    }
    public record BatchBackfill(List<Backfill> jobs) {}
    public record BatchBackfillPreview(String token,List<BackfillPreview> jobs,List<Map<String,String>> issues,String expiresAt) {}
    public record BatchBackfillSubmit(String token,boolean confirmed,String requestKey) {}
    public record BackfillSubmit(String token, boolean confirmed, String requestKey) {}
    public record BackfillRetry(List<LocalDate> dates) {}
    public record JobRetryAttempt(int number, String name, String nativeId, String ddl, String status,
                                  String error, String createdAt, String finishedAt, Map<String,Object> nativeFields) {}
    public record Operation(String id, String type, String jobId, String name, String target, Integer version,
                            String status, String createdAt, String finishedAt, String error,
                            Map<String, Object> payload, List<Tag> tags) {}
}
