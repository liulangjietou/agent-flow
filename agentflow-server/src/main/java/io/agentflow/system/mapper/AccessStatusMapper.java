package io.agentflow.system.mapper;

import io.agentflow.mybatis.SqlRow;
import java.sql.Timestamp;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 接入状态的只读查询，只取数量、状态和时间，不取人员、地址与凭据。
 * @author owlzhangfq@gmail.com
 */
@Mapper
public interface AccessStatusMapper {
    /** 本租户账号总数、在用数和已启用多因素认证的在用数。 */
    SqlRow accounts(@Param("tenantId") String tenantId);

    /** 最近一次本地登录成功的时间。 */
    Timestamp lastLocalLogin(@Param("tenantId") String tenantId);

    /** 已保存的企业身份源数量。 */
    int savedProviders(@Param("tenantId") String tenantId);

    /** 各渠道每种投递状态最近一次出现的时间。 */
    List<SqlRow> deliveries(@Param("tenantId") String tenantId);

    /** 最近的助手运行观测，由新到旧。 */
    List<String> recentRuns(@Param("tenantId") String tenantId, @Param("limit") int limit);

    /** 最近一次手动归档的时间。 */
    Timestamp lastRetentionRun(@Param("tenantId") String tenantId);
}
