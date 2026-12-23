package io.agentflow.organization;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import io.agentflow.api.idempotency.IdempotencyExecutor;
import io.agentflow.common.CurrentActor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 审批人为自己设置有期限代理；原审批人固定为当前登录人，不能代他人授权。
 * @author owlzhangfq@gmail.com
 */
@RestController
@Validated
@RequestMapping("/api/v1/my-approval-proxies")
public class MyApprovalProxyController {
    private final CurrentActor actors;
    private final ApprovalProxyService service;
    private final ApprovalProxyViews views;
    private final IdempotencyExecutor idempotency;

    /** 与管理入口共用授权规则、投影和幂等机制。 */
    public MyApprovalProxyController(CurrentActor actors, ApprovalProxyService service, ApprovalProxyViews views, IdempotencyExecutor idempotency) {
        this.actors = actors;
        this.service = service;
        this.views = views;
        this.idempotency = idempotency;
    }

    /** 返回本人作为原审批人或代理人的记录，以及本部署是否允许自助设置。 */
    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<MyPage> list(@RequestParam Map<String, String> raw) {
        var actor = actors.actor();
        var query = OrganizationQuery.parse(raw, Set.of("afterId", "limit"));
        var person = service.self(actor);
        var page = views.page(actor.tenantId(), person.map(value -> service.involving(actor, value.id(), query.afterId(), query.limit()))
                .orElseGet(List::of), query.limit());
        return noStore(new MyPage(person.filter(OrganizationPerson::canApprove).isPresent() && service.selfServiceEnabled(),
                person.map(OrganizationPerson::id).orElse(null), page.items(), page.nextAfterId(), page.observedAt()));
    }

    /** 可选代理人只返回编号和姓名；流程按标识合并，只列出最新发布版本。 */
    @GetMapping("/options")
    @Transactional(readOnly = true)
    public ResponseEntity<ApprovalProxyService.Options> options(@RequestParam(defaultValue = "") @Size(max = 100) String person,
                                                                @RequestParam(defaultValue = "") @Size(max = 100) String process) {
        return noStore(service.options(actors.actor(), person, process));
    }

    /** 设置本人的代理，覆盖所选版本或该流程全部版本。 */
    @PostMapping
    public ResponseEntity<String> create(@RequestBody CreateInput body, HttpServletRequest request) {
        var actor = actors.actor();
        return idempotency.execute(request, HttpStatus.CREATED, () -> receipt(service.createOwn(actor, body.definitionId(), body.scope(),
                body.substituteId(), body.startsAt(), body.endsAt(), body.reason())));
    }

    /** 只能撤销自己作为原审批人的授权；关闭自助功能后仍可收回。 */
    @PostMapping("/{id}/revoke")
    public ResponseEntity<String> revoke(@PathVariable UUID id, @Valid @RequestBody RevokeInput body, HttpServletRequest request) {
        var actor = actors.actor();
        return idempotency.execute(request, HttpStatus.OK, () -> receipt(service.revokeOwn(actor, id, body.expectedRevision(), body.reason())));
    }

    private static ApprovalProxyController.Receipt receipt(ApprovalProxy proxy) { return new ApprovalProxyController.Receipt(proxy.id(), proxy.revision()); }
    private static <T> ResponseEntity<T> noStore(T body) { return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body); }

    /**
     * canCreate 为 false 时页面只展示已有记录。
     * @author owlzhangfq@gmail.com
     */
    public record MyPage(boolean canCreate, UUID personId, List<ApprovalProxyViews.View> items, String nextAfterId, Instant observedAt) { }

    /**
     * 不接受原审批人字段，未知字段显式失败。
     * @author owlzhangfq@gmail.com
     */
    public record CreateInput(UUID definitionId, ApprovalProxy.Scope scope, UUID substituteId, Instant startsAt, Instant endsAt, String reason) {
        /** 不能夹带他人的身份作为原审批人。 */
        @JsonAnySetter public void rejectUnknown(String name, Object value) { throw new IllegalArgumentException("Unknown approval proxy creation field"); }
    }

    /**
     * 撤销针对已经读取过的修订并说明原因。
     * @author owlzhangfq@gmail.com
     */
    public record RevokeInput(@NotNull @Positive Long expectedRevision, String reason) {
        /** 撤销不能修改原授权内容。 */
        @JsonAnySetter public void rejectUnknown(String name, Object value) { throw new IllegalArgumentException("Unknown approval proxy revocation field"); }
    }
}
