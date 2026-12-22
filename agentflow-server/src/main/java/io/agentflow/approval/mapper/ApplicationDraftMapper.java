package io.agentflow.approval.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 草稿删除的 SQL 映射，参与调用方已有的数据库事务。
 *
 * @author owlzhangfq@gmail.com
 */
@Mapper
public interface ApplicationDraftMapper {
    /** 统计仍在排队或执行的草稿助手运行。 */
    int countActiveAssistRuns(@Param("tenantId") String tenantId, @Param("applicationId") String applicationId);

    /** 先删除助手运行的状态历史，再删除运行本身。 */
    int deleteAssistTransitions(@Param("tenantId") String tenantId, @Param("applicationId") String applicationId);

    /** 删除草稿助手运行。 */
    int deleteAssistRuns(@Param("tenantId") String tenantId, @Param("applicationId") String applicationId);

    /** 状态和版本仍与加锁时一致才删除申请。 */
    int deleteDraft(@Param("tenantId") String tenantId, @Param("applicationId") String applicationId, @Param("version") long version);
}
