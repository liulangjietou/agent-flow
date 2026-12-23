package io.agentflow.definition.mapper;

import io.agentflow.mybatis.SqlRow;
import java.sql.Timestamp;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 流程发起范围的 SQL 映射，参与调用方已有的数据库事务。
 *
 * @author owlzhangfq@gmail.com
 */
@Mapper
public interface DefinitionStartScopeRepositoryMapper {
    /** 追加一条范围调整。 */
    int append(@Param("tenantId") String tenantId, @Param("processKey") String processKey, @Param("revision") long revision,
               @Param("rulesJson") String rulesJson, @Param("changedBy") String changedBy, @Param("authorizedRole") String authorizedRole,
               @Param("changedAt") Timestamp changedAt, @Param("reason") String reason);

    /** 按修订倒序读取一个流程的调整。 */
    List<SqlRow> history(@Param("tenantId") String tenantId, @Param("processKey") String processKey, @Param("limit") int limit);

    /** 读取租户内各流程修订号最大的范围。 */
    List<SqlRow> currentAll(@Param("tenantId") String tenantId);
}
