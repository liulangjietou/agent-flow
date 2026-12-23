package io.agentflow.approval.operations.mapper;

import io.agentflow.mybatis.SqlRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.sql.Timestamp;
import java.util.List;

/**
 * 审计事件分批归档留存 SQL 映射。
 * @author owlzhangfq@gmail.com
 */
@Mapper
public interface AuditRetentionMapper {
    /** 锁定一批早于截止时刻的热表审计记录；在审申请和预算复核引用的事件留在热表，其他归档正在处理的行直接跳过。 */
    List<SqlRow> findExpiredBatch(
            @Param("tenantId") String tenantId,
            @Param("cutoff") Timestamp cutoff,
            @Param("limit") int limit);

    /** 将审计事实写入归档表；归档表已有同一事件说明两侧数据不一致，按唯一约束失败并回滚整批。 */
    int insertArchive(
            @Param("id") String id,
            @Param("tenantId") String tenantId,
            @Param("eventId") String eventId,
            @Param("aggregateType") String aggregateType,
            @Param("aggregateId") String aggregateId,
            @Param("aggregateVersion") long aggregateVersion,
            @Param("applicationId") String applicationId,
            @Param("action") String action,
            @Param("actorId") String actorId,
            @Param("payloadJson") String payloadJson,
            @Param("occurredAt") Timestamp occurredAt,
            @Param("archivedAt") Timestamp archivedAt);

    /** 仅在成功写入归档表后从热表删除同一条记录。 */
    int deleteFromHotTable(@Param("tenantId") String tenantId, @Param("id") String id);

    /** 记录一次留存归档执行台账。 */
    int insertRun(
            @Param("id") String id,
            @Param("tenantId") String tenantId,
            @Param("cutoffAt") Timestamp cutoffAt,
            @Param("archivedCount") int archivedCount,
            @Param("triggeredBy") String triggeredBy,
            @Param("executedAt") Timestamp executedAt);

    /** 查询指定租户最近归档执行记录。 */
    List<SqlRow> listRuns(@Param("tenantId") String tenantId, @Param("limit") int limit);

    /** 统计指定租户已归档审计总数。 */
    List<SqlRow> countArchived(@Param("tenantId") String tenantId);

    /** 与归档使用同一组条件，统计到 limit 为止。 */
    int countExpired(@Param("tenantId") String tenantId, @Param("cutoff") Timestamp cutoff, @Param("limit") int limit);
}
