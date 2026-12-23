package io.agentflow.agent.insights;

import io.agentflow.common.CurrentActor;
import io.agentflow.common.SystemRole;
import java.time.Instant;
import java.time.ZoneOffset;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 租户级运行统计入口，仅管理员可读；本人记录仍走原用量接口。
 * @author owlzhangfq@gmail.com
 */
@RestController
public class AgentInsightsController {
    private final CurrentActor actors;
    private final AgentInsightsService insights;

    /** 租户与角色只来自请求认证上下文。 */
    public AgentInsightsController(CurrentActor actors, AgentInsightsService insights) { this.actors = actors; this.insights = insights; }

    /** 返回聚合结果，不含单次运行、人员或单据标识。 */
    @GetMapping("/api/v1/operations/agent-usage")
    public ResponseEntity<AgentInsightsReport> read(@RequestParam MultiValueMap<String, String> raw) {
        var actor = actors.actor();
        actor.requireRole(SystemRole.ADMIN);
        Instant now = Instant.now();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(insights.read(actor.tenantId(), AgentInsightsQuery.parse(raw, now.atOffset(ZoneOffset.UTC).toLocalDate()), now));
    }
}
