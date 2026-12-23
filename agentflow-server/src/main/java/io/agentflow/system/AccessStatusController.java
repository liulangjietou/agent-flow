package io.agentflow.system;

import io.agentflow.common.CurrentActor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 企业接入状态接口（仅当前租户 ADMIN）。
 * @author owlzhangfq@gmail.com
 */
@RestController
@RequestMapping("/api/v1/operations/access-status")
public class AccessStatusController {
    private final AccessStatusService service;
    private final CurrentActor currentActor;

    /** 注入当前主体与查询服务。 */
    public AccessStatusController(AccessStatusService service, CurrentActor currentActor) { this.service = service; this.currentActor = currentActor; }

    /** 只汇总已有事实，不登录、不调用模型、不发送消息。 */
    @GetMapping
    public ResponseEntity<AccessStatusService.Report> status() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.status(currentActor.actor()));
    }
}
