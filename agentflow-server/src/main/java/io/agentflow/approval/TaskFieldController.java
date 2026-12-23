package io.agentflow.approval;

import io.agentflow.approval.process.TaskFieldService;
import io.agentflow.api.idempotency.IdempotencyExecutor;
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
 * 审批中填写字段及查看修改记录的接口。
 * @author owlzhangfq@gmail.com
 */
@RestController
@RequestMapping("/api/v1")
public class TaskFieldController {
    private final TaskFieldService service;
    private final ApprovalApplicationFacade applications;
    private final IdempotencyExecutor idempotency;

    /** 控制器只处理协议边界和成功回放。 */
    public TaskFieldController(TaskFieldService service, ApprovalApplicationFacade applications, IdempotencyExecutor idempotency) {
        this.service = service; this.applications = applications; this.idempotency = idempotency;
    }

    /** 读取当前任务可填写的字段。 */
    @GetMapping("/tasks/{taskId}/fields")
    public ResponseEntity<TaskFieldService.Editable> editable(@PathVariable String taskId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.editable(taskId));
    }

    /** 按拟修改的内容查看哪些字段适用；只读，不需要幂等键。 */
    @PostMapping("/tasks/{taskId}/fields/preview")
    public ResponseEntity<TaskFieldService.Editable> preview(@PathVariable String taskId, @Valid @RequestBody TaskFieldService.FillInput input) {
        service.requireActor();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.preview(taskId, input));
    }

    /** 保存本节点填写的字段，任务仍需另行办理。 */
    @PostMapping("/tasks/{taskId}/fields")
    public ResponseEntity<String> fill(@PathVariable String taskId, @Valid @RequestBody TaskFieldService.FillInput input, HttpServletRequest request) {
        service.requireActor();
        return idempotency.execute(request, HttpStatus.OK, () -> service.fill(taskId, input));
    }

    /** 申请读取授权通过后，按查看人的字段权限返回修改记录。 */
    @GetMapping("/applications/{id}/field-changes")
    public ResponseEntity<List<TaskFieldService.Change>> history(@PathVariable UUID id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.history(applications.get(id)));
    }
}
