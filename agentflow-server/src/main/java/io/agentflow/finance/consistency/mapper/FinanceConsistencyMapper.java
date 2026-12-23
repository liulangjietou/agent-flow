package io.agentflow.finance.consistency.mapper;

import io.agentflow.mybatis.SqlRow;
import java.sql.Timestamp;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 财务一致性检查的只读索引；只取状态与标识，金额和账户仍由原业务读取。
 * @author owlzhangfq@gmail.com
 */
@Mapper
public interface FinanceConsistencyMapper {
    /** 占用未结束、结果有争议或停止后仍有授权的采购付款；已正常结算的不返回。 */
    List<SqlRow> procurements(@Param("tenant") String tenant, @Param("start") Timestamp start, @Param("end") Timestamp end, @Param("limit") int limit);

    /** 已批准但没有确认付款成功，或停止后仍有授权的报销。 */
    List<SqlRow> expenses(@Param("tenant") String tenant, @Param("start") Timestamp start, @Param("end") Timestamp end, @Param("limit") int limit);
}
