package io.agentflow.definition;

import io.agentflow.common.CurrentActor;
import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import io.agentflow.common.SystemRole;
import io.agentflow.api.idempotency.IdempotencyExecutor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 流程管理员维护流程发起范围，按流程标识对全部版本生效。
 * @author owlzhangfq@gmail.com
 */
@RestController
@RequestMapping("/api/v1/process-definitions/{id}/start-scope")
public class DefinitionStartScopeController {
    private final CurrentActor actors;
    private final DefinitionStartScopeService service;
    private final IdempotencyExecutor idempotency;

    /** 复用写请求事务和幂等机制。 */
    public DefinitionStartScopeController(CurrentActor actors, DefinitionStartScopeService service, IdempotencyExecutor idempotency) {
        this.actors = actors;
        this.service = service;
        this.idempotency = idempotency;
    }

    /** 读取当前范围、可选对象和最近调整。 */
    @GetMapping
    public ResponseEntity<DefinitionStartScopeService.View> view(@PathVariable UUID id) {
        requireAdministrator();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.view(actors.actor().tenantId(), id));
    }

    /** 整体替换规则；空规则恢复为全员可发起。 */
    @PostMapping
    public ResponseEntity<String> change(@PathVariable UUID id, @Valid @RequestBody ChangeRequest body, HttpServletRequest request) {
        requireAdministrator();
        return idempotency.execute(request, HttpStatus.OK,
                () -> service.change(actors.actor(), id, body.expectedRevision(), body.rules(), body.reason()));
    }

    private void requireAdministrator() {
        var actor = actors.actor();
        if (!actor.hasRole(SystemRole.ADMIN) && !actor.hasRole(SystemRole.PROCESS_ADMIN)) {
            throw new DomainException(ErrorCode.FORBIDDEN, "Process administrator role is required");
        }
    }

    /**
     * 完整的新范围，不接受操作者身份。
     * @author owlzhangfq@gmail.com
     */
    public record ChangeRequest(@PositiveOrZero long expectedRevision, @NotNull List<String> rules, String reason) { }
}
