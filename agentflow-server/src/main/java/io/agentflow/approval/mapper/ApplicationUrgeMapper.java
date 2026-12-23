package io.agentflow.approval.mapper;

import java.sql.Timestamp;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 催办间隔的 SQL 映射；以已提交的催办审计为准，不另存计数。
 *
 * @author owlzhangfq@gmail.com
 */
@Mapper
public interface ApplicationUrgeMapper {
    /** 读取本申请最近一次催办时间。 */
    Timestamp lastUrgedAt(@Param("tenantId") String tenantId, @Param("applicationId") String applicationId);
}
