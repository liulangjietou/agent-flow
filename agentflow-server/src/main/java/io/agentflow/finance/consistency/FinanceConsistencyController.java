package io.agentflow.finance.consistency;

import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import io.agentflow.common.SystemRole;
import io.agentflow.expense.reporting.ExpenseReportQueryParameters;
import io.agentflow.common.CurrentActor;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 财务一致性检查的只读入口，角色与报表相同，逐单权限由服务继续核对。
 * @author owlzhangfq@gmail.com
 */
@RestController
public class FinanceConsistencyController {
    private static final Set<String> KEYS = Set.of("from", "to");
    private final CurrentActor actors;
    private final FinanceConsistencyService consistency;

    /** 日期校验沿用财务报表的入口规则。 */
    public FinanceConsistencyController(CurrentActor actors, FinanceConsistencyService consistency) { this.actors = actors; this.consistency = consistency; }

    /** 财务明细不得被浏览器或代理缓存。 */
    @GetMapping("/api/v1/reports/finance-consistency")
    public ResponseEntity<FinanceConsistencyService.Result> check(@RequestParam MultiValueMap<String, String> raw) {
        actors.actor().requireRole(SystemRole.FINANCE);
        if (!KEYS.containsAll(raw.keySet())) throw new DomainException(ErrorCode.INVALID_EXPENSE_REPORT_QUERY, "Only from and to are accepted for finance consistency");
        Instant now = Instant.now();
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(consistency.check(ExpenseReportQueryParameters.parse(raw, now.atOffset(ZoneOffset.UTC).toLocalDate()), now));
    }
}
