package io.agentflow.approval.operations.mapper;

import io.agentflow.mybatis.SqlRow;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 审批耗时与积压的聚合查询，不读取审批正文。
 * @author owlzhangfq@gmail.com
 */
@Mapper
public interface ApprovalEfficiencyMapper {
    /** 整轮耗时，dimension 决定分组。 */
    List<SqlRow> rounds(@Param("scope") Scope scope, @Param("dimension") Dimension dimension, @Param("limit") int limit);

    /** 节点办理耗时。 */
    List<SqlRow> nodes(@Param("scope") Scope scope, @Param("limit") int limit);

    /** 无法对应流程历史的轮次数。 */
    long unverifiedRounds(@Param("scope") Scope scope);

    /** 当前等待的节点，合计不受 limit 影响。 */
    List<SqlRow> waitingNodes(@Param("scope") Scope scope, @Param("now") Timestamp now, @Param("limit") int limit);

    /** 一个节点当前等待的申请。 */
    List<SqlRow> waitingApprovals(@Param("scope") Scope scope, @Param("nodeId") String nodeId, @Param("afterStartedAt") Timestamp afterStartedAt,
            @Param("afterId") String afterId, @Param("limit") int limit);

    /**
     * 整轮统计的分组方式。
     * @author owlzhangfq@gmail.com
     */
    enum Dimension { TOTAL, VERSION, ORGANIZATION, ROUND_NUMBER }

    /**
     * 轮次范围。current 为 true 时只取当前在审轮次，忽略日期；organization 是转义后的匹配串，为空表示不筛选。
     * @author owlzhangfq@gmail.com
     */
    record Scope(String tenantId, boolean current, OffsetDateTime from, OffsetDateTime to, String processKey, Long definitionVersion, String organization) { }
}
