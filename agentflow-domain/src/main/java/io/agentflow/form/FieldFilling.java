package io.agentflow.form;

import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 审批节点填写已授权字段的规则：只接受本节点可编辑的字段，其他字段只允许因自动计算而变化。
 * @author owlzhangfq@gmail.com
 */
final class FieldFilling {
    private FieldFilling() { }

    /** 合并后按提交规则完整校验，保证后续条件和业务节点读到的内容仍然有效。 */
    static Map<String, Object> fill(FormSchema schema, String nodeId, Map<String, Object> current, Map<String, Object> changes) {
        Set<String> editable = schema.editableFields(nodeId, current).stream().map(FormSchema.Field::key).collect(Collectors.toSet());
        if (changes.isEmpty() || !editable.containsAll(changes.keySet())) {
            throw new DomainException(ErrorCode.TASK_FIELD_NOT_EDITABLE, "Only fields granted to the current node can be filled");
        }
        var merged = new LinkedHashMap<>(current);
        merged.putAll(changes);
        Map<String, Object> accepted;
        try { accepted = schema.validateSubmission(merged); }
        catch (FormValidationException invalid) {
            var own = invalid.fieldErrors().entrySet().stream().filter(entry -> editable.contains(entry.getKey().split("[.\\[]", 2)[0]))
                    .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
            // 其他字段可能对办理人隐藏，不能通过错误明细暴露它们。
            if (own.isEmpty()) throw conflict();
            throw new FormValidationException(own);
        }
        for (var field : schema.fields()) {
            if (!editable.contains(field.key()) && field.calculation() == null
                    && !Objects.equals(current.get(field.key()), accepted.get(field.key()))) throw conflict();
        }
        return accepted;
    }

    private static DomainException conflict() {
        return new DomainException(ErrorCode.TASK_FIELD_CHANGE_CONFLICT, "The change would clear or invalidate content outside the granted fields");
    }
}
