package io.agentflow.organization;

import io.agentflow.common.CurrentActor;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * 登录用户填写和查看表单时使用的人员、部门名称；目录管理仍只对管理员开放。
 * @author owlzhangfq@gmail.com
 */
@RestController
@Validated
@RequestMapping("/api/v1/organization/choices")
public class OrganizationChoiceController {
    private static final int MAX_IDS = 100;

    private final CurrentActor actors;
    private final OrganizationChoices choices;

    /** 租户只取自当前登录身份。 */
    public OrganizationChoiceController(CurrentActor actors, OrganizationChoices choices) { this.actors = actors; this.choices = choices; }

    /** 按名称查找在用人员或部门。 */
    @GetMapping
    @Transactional(readOnly = true)
    public ResponseEntity<List<OrganizationChoices.Choice>> search(@RequestParam OrganizationChoices.Kind kind,
                                                                   @RequestParam(defaultValue = "") @Size(max = 100) String name) {
        return noStore(choices.search(actors.actor().tenantId(), kind, name));
    }

    /** 按标识读取当前名称，供已保存内容回显。 */
    @GetMapping("/names")
    @Transactional(readOnly = true)
    public ResponseEntity<List<OrganizationChoices.Choice>> names(@RequestParam OrganizationChoices.Kind kind,
                                                                  @RequestParam @NotEmpty @Size(max = MAX_IDS) List<UUID> ids) {
        return noStore(choices.resolve(actors.actor().tenantId(), kind, ids));
    }

    private static <T> ResponseEntity<T> noStore(T body) { return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body); }
}
