package io.agentflow.approval;

import io.agentflow.api.idempotency.IdempotencyExecutor;
import io.agentflow.approval.process.TaskReassignmentService;
import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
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
 * 管理员查看本轮待办责任并改派；普通转交仍由当前责任人在待办中发起。
 * @author owlzhangfq@gmail.com
 */
@RestController
@RequestMapping("/api/v1/applications/{id}/rounds/{roundNo}/runtime/tasks")
public class TaskReassignmentController {
    private final TaskReassignmentService service;
    private final IdempotencyExecutor idempotency;

    /** 应用服务承担业务规则，控制器只处理协议边界和成功回放。 */
    public TaskReassignmentController(TaskReassignmentService service, IdempotencyExecutor idempotency) {
        this.service = service; this.idempotency = idempotency;
    }

    /** 读取本轮未完成待办及当前可办理人员。 */
    @GetMapping
    public ResponseEntity<List<TaskReassignmentService.Item>> pending(@PathVariable UUID id, @PathVariable int roundNo, HttpServletRequest request) {
        requireNoQuery(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.pending(id, roundNo));
    }

    /** 读取此待办可以改派的有效审批人。 */
    @GetMapping("/{taskId}/targets")
    public ResponseEntity<List<String>> targets(@PathVariable UUID id, @PathVariable int roundNo, @PathVariable String taskId, HttpServletRequest request) {
        requireNoQuery(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.targets(id, roundNo, taskId));
    }

    /** 改派原因和版本随原请求固定，重放前仍要求当前管理员身份。 */
    @PostMapping("/{taskId}/reassign")
    public ResponseEntity<String> reassign(@PathVariable UUID id, @PathVariable int roundNo, @PathVariable String taskId,
            @Valid @RequestBody TaskReassignmentService.Input input, HttpServletRequest request) {
        requireNoQuery(request);
        service.requireAdministrator();
        var response = idempotency.execute(request, HttpStatus.OK, () -> service.reassign(id, roundNo, taskId, input));
        return ResponseEntity.status(response.getStatusCode()).headers(response.getHeaders()).cacheControl(CacheControl.noStore()).body(response.getBody());
    }

    private static void requireNoQuery(HttpServletRequest request) {
        if (request.getQueryString() != null) throw new DomainException(ErrorCode.INVALID_INSTANCE_QUERY, "Reassignment operations do not accept query parameters");
    }
}
