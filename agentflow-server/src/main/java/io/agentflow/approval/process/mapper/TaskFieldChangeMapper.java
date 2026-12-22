package io.agentflow.approval.process.mapper;

import io.agentflow.mybatis.SqlRow;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 审批节点填写记录的 SQL 映射；记录只追加。
 *
 * @author owlzhangfq@gmail.com
 */
@Mapper
public interface TaskFieldChangeMapper {
    /** 同一申请版本只能对应一次修改。 */
    int append(@Param("id") String id, @Param("tenantId") String tenantId, @Param("applicationId") String applicationId,
               @Param("roundNo") int roundNo, @Param("applicationVersion") long applicationVersion, @Param("taskId") String taskId,
               @Param("nodeId") String nodeId, @Param("nodeName") String nodeName, @Param("actorId") String actorId,
               @Param("beforeJson") String beforeJson, @Param("afterJson") String afterJson, @Param("changedAt") OffsetDateTime changedAt);

    /** 按发生顺序读取申请的全部修改。 */
    List<SqlRow> findAll(@Param("tenantId") String tenantId, @Param("applicationId") String applicationId);
}
