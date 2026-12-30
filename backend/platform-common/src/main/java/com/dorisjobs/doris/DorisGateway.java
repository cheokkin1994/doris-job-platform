package com.dorisjobs.doris;

import static com.dorisjobs.model.Models.*;
import java.time.LocalDate;
import java.util.*;

public interface DorisGateway {
    static String field(Map<String,Object> row, String name) { return row.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(name)).map(e -> Objects.toString(e.getValue(), "")).findFirst().orElse(""); }
    record NativeJob(String id, String name, String status, String sql) {}
    record WriteResult(String status, String error, Integer code, String sqlState) {}
    /** 使用只读账号读取可见表及字段，供目标表选择与结构验证。 */
    List<TableInfo> tables();
    /** 使用只读账号浏览可见业务库，过滤系统库。 */
    default List<String> databases() {
        return tables().stream().map(t -> t.name().substring(0, t.name().indexOf('.'))).distinct().sorted().toList();
    }
    /** 只执行执行计划检查，校验日期字段和计算 SQL 与目标结构的兼容性。 */
    void validate(Draft definition);
    /** 一次预览独享元数据快照和连接；不能用于实际写入前的分区复核。 */
    interface BackfillValidation extends AutoCloseable {
        boolean tableExists(String target);
        void validate(Draft definition);
        PartitionPlan planPartition(String target,String dateColumn,LocalDate day);
        @Override void close();
    }
    default BackfillValidation openBackfillValidation(){
        DorisGateway gateway=this;
        return new BackfillValidation(){
            public boolean tableExists(String target){return gateway.tables().stream().anyMatch(t->t.name().equals(target));}
            public void validate(Draft definition){gateway.validate(definition);}
            public PartitionPlan planPartition(String target,String column,LocalDate day){return gateway.planPartition(target,column,day);}
            public void close(){}
        };
    }
    /** 使用只读连接执行查询并限制返回行数，保存 Statement 以支持取消。 */
    QueryResult query(String queryId, String sql);
    /** 尝试取消正在执行的只读查询，不提交新的业务写入。 */
    void cancel(String queryId);
    /** 读取 Doris 原生 INSERT Job 并转成平台使用的状态模型。 */
    List<NativeJob> jobs();
    default List<NativeJob> jobsForIds(List<String> ids){return jobs().stream().filter(j->ids.contains(j.id())).toList();}
    /** 创建 Doris Job 并读取远端结果以确认其 ID 和名称。 */
    NativeJob create(String name, String ddl, String target);
    /** 核对远端身份后执行调度管理，并再次查询确认暂停、恢复或删除结果。 */
    void action(NativeJob job, String action);
    /** 读取指定 Doris Job 的 Task，统一时间格式后返回。 */
    List<Map<String, Object>> tasks(String nativeId);
    /** 把上海业务日转换为远端查询边界，仅读取对应日期的 Task。 */
    default List<Map<String,Object>> tasksForDay(String nativeId,LocalDate day){
        return tasks(nativeId).stream().filter(t->field(t,"CreateTime").startsWith(day.toString())).toList();
    }
    /** 为原生 Task 时间补上可追踪的时区偏移，同时保留原始时间文本。 */
    default List<Map<String,Object>> normalizeTaskTimes(List<Map<String,Object>> tasks){return tasks;}
    record PartitionPlan(String name, String createSql) {}
    /** 查找已存在的独立日分区；需要建分区时要求走确认提交流程。 */
    String partition(String target, String dateColumn, LocalDate day);
    /** 只读检查分区和表结构，必要时生成待确认的建日分区 SQL。 */
    default PartitionPlan planPartition(String target,String dateColumn,LocalDate day) {
        return new PartitionPlan(partition(target,dateColumn,day),null);
    }
    /** 按需创建日分区并重新核对边界；异常时先检查远端是否已经创建。 */
    default String ensurePartition(String target,String dateColumn,LocalDate day) {
        return partition(target,dateColumn,day);
    }
    record TableOutput(String target,String todayPartition,String latestPartition,Boolean hasTodayData,String error) {}
    /** 读取最新及今日分区，并实际查询今日分区是否至少有一行数据。 */
    default TableOutput tableOutput(String target,String dateColumn,LocalDate day){
        return new TableOutput(target,null,null,null,"当前连接不支持分区产出检查");
    }
    /** 通过管理连接提交单条 SQL，受查询超时限制。 */
    void write(String sql);
    /** 在同一 JDBC 批次中提交多条独立 SQL，分别保留执行结果。 */
    List<WriteResult> writeBatch(List<String> statements);
    /** 按目标库和 Label 查询写入状态；未查到时保持运行中，不重新提交 SQL。 */
    WriteResult writeStatus(String target, String label);
}
