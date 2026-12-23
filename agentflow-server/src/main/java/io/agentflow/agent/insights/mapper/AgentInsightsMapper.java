package io.agentflow.agent.insights.mapper;

import io.agentflow.mybatis.SqlRow;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 租户运行观测的只读索引；复核正文只在服务端比对，不进入响应。
 * @author owlzhangfq@gmail.com
 */
@Mapper
public interface AgentInsightsMapper {
    /** 范围内的运行总数，用于在读取前拒绝过大的范围。 */
    long count(@Param("tenant") String tenant, @Param("start") OffsetDateTime start, @Param("end") OffsetDateTime end, @Param("kind") String kind);

    /** 按记录时间与运行编号逐页读取，附带同一运行的复核状态。 */
    List<SqlRow> page(@Param("tenant") String tenant, @Param("start") OffsetDateTime start, @Param("end") OffsetDateTime end, @Param("kind") String kind,
                      @Param("afterTime") OffsetDateTime afterTime, @Param("afterRun") String afterRun, @Param("afterKind") String afterKind, @Param("limit") int limit);
}
