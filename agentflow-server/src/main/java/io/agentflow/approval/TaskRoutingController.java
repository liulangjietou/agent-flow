package io.agentflow.approval;

import io.agentflow.api.idempotency.IdempotencyExecutor;
import io.agentflow.approval.process.TaskRoutingService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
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
 * 退回指定节点与追加审批人使用独立协议，不混入原有审批动作。
 * @author owlzhangfq@gmail.com
 */
@RestController
@RequestMapping("/api/v1/tasks/{taskId}")
public class TaskRoutingController {
    private final TaskRoutingService service;
    private final IdempotencyExecutor idempotency;

    /** 控制器只处理协议边界和成功回放。 */
    public TaskRoutingController(TaskRoutingService service, IdempotencyExecutor idempotency) {
        this.service = service; this.idempotency = idempotency;
    }

    /** 读取当前任务可退回的节点和可追加的审批人。 */
    @GetMapping("/routing")
    public ResponseEntity<TaskRoutingService.Options> options(@PathVariable String taskId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.options(taskId));
    }

    /** 退回到本轮已经办理过的节点。 */
    @PostMapping("/return-to-node")
    public ResponseEntity<String> returnTo(@PathVariable String taskId, @Valid @RequestBody TaskRoutingService.ReturnInput input, HttpServletRequest request) {
        service.requireActor();
        return idempotency.execute(request, HttpStatus.OK, () -> service.returnTo(taskId, input));
    }

    /** 同意并追加一名审批人。 */
    @PostMapping("/additional-approver")
    public ResponseEntity<String> append(@PathVariable String taskId, @Valid @RequestBody TaskRoutingService.AppendInput input, HttpServletRequest request) {
        service.requireActor();
        return idempotency.execute(request, HttpStatus.OK, () -> service.append(taskId, input));
    }
}
