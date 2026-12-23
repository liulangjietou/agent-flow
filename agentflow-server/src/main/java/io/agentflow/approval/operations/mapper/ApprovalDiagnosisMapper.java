package io.agentflow.approval.operations.mapper;

import io.agentflow.mybatis.SqlRow;
import java.sql.Timestamp;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 诊断所需的只读批量查询；每批申请的语句数固定，不随行数增长。
 * @author owlzhangfq@gmail.com
 */
@Mapper
public interface ApprovalDiagnosisMapper {
    /** 按创建时间扫描租户内仍在审的申请及其当前轮次。 */
    List<SqlRow> applications(@Param("tenantId") String tenantId, @Param("processKey") String processKey, @Param("definitionVersion") Long definitionVersion,
            @Param("applicationId") String applicationId, @Param("from") Timestamp from, @Param("to") Timestamp to,
            @Param("afterTime") Timestamp afterTime, @Param("afterId") String afterId, @Param("limit") int limit);

    /** 定时等待及执行失败的原定时任务。 */
    List<SqlRow> timers(@Param("instances") Collection<String> instances);

    /** 等待外部事件的订阅。 */
    List<SqlRow> events(@Param("instances") Collection<String> instances);

    /** 尚未推进流程的外部服务操作。 */
    List<SqlRow> services(@Param("tenantId") String tenantId, @Param("instances") Collection<String> instances);

    /** 本轮调用过的子申请及其当前状态。 */
    List<SqlRow> children(@Param("tenantId") String tenantId, @Param("instances") Collection<String> instances);

    /** 保存过职责约束的实例；只有这些实例需要逐任务核对回避。 */
    List<String> constrainedInstances(@Param("instances") Collection<String> instances, @Param("snapshotPattern") String snapshotPattern, @Param("names") Collection<String> names);

    /** 当前有人代理办理的原审批人。 */
    List<String> proxiedPrincipals(@Param("tenantId") String tenantId, @Param("subjects") Collection<String> subjects, @Param("now") Timestamp now);

    /** 各申请最近一次催办时间。 */
    List<SqlRow> lastUrges(@Param("tenantId") String tenantId, @Param("applications") Collection<String> applications);
}
