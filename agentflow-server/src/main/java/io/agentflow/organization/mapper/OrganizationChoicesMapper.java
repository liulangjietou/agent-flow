package io.agentflow.organization.mapper;

import io.agentflow.mybatis.SqlRow;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 表单选择人员和部门时的目录查询，始终限定租户。
 *
 * @author owlzhangfq@gmail.com
 */
@Mapper
public interface OrganizationChoicesMapper {
    /** 按姓名查找在用人员。 */
    List<SqlRow> people(@Param("tenantId") String tenantId, @Param("pattern") String pattern, @Param("limit") int limit);

    /** 按名称查找在用部门。 */
    List<SqlRow> departments(@Param("tenantId") String tenantId, @Param("pattern") String pattern, @Param("limit") int limit);

    /** 读取人员名称，包括已停用人员。 */
    List<SqlRow> peopleByIds(@Param("tenantId") String tenantId, @Param("ids") List<String> ids);

    /** 读取部门名称，包括已停用部门。 */
    List<SqlRow> departmentsByIds(@Param("tenantId") String tenantId, @Param("ids") List<String> ids);
}
