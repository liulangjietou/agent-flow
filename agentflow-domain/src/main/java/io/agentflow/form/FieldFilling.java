package io.agentflow.form;

import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import java.util.LinkedHashMap;
import java.util.List;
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
        Set<String> granted = keys(schema.grantedFields(nodeId));
        if (changes.isEmpty()) throw notEditable();
        var merged = merge(granted, current, changes);
        // 授权由节点配置决定，是否适用由修改后的内容决定；仍不适用的字段不能带着内容提交。
        Set<String> applicable = keys(schema.editableFields(nodeId, merged));
        if (schema.fields().stream().anyMatch(field -> changes.containsKey(field.key()) && !applicable.contains(field.key())
                && !FormSchema.empty(changes.get(field.key()), field.type()))) throw notEditable();
        Map<String, Object> accepted;
        try { accepted = schema.validateSubmission(merged); }
        catch (FormValidationException invalid) {
            var own = invalid.fieldErrors().entrySet().stream().filter(entry -> granted.contains(entry.getKey().split("[.\\[]", 2)[0]))
                    .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
            // 其他字段可能对办理人隐藏，不能通过错误明细暴露它们。
            if (own.isEmpty()) throw conflict();
            throw new FormValidationException(own);
        }
        for (var field : schema.fields()) {
            if (!granted.contains(field.key()) && field.calculation() == null
                    && !Objects.equals(current.get(field.key()), accepted.get(field.key()))) throw conflict();
        }
        return accepted;
    }

    /** 拟修改内容应用显示条件和自动计算后的结果；填写尚未完成，不校验必填和格式。 */
    static Map<String, Object> propose(FormSchema schema, String nodeId, Map<String, Object> current, Map<String, Object> changes) {
        var merged = merge(keys(schema.grantedFields(nodeId)), current, changes);
        return FormRules.apply(schema.fields(), schema.fieldTypes(), merged).values();
    }

    private static Map<String, Object> merge(Set<String> granted, Map<String, Object> current, Map<String, Object> changes) {
        if (!granted.containsAll(changes.keySet())) throw notEditable();
        var merged = new LinkedHashMap<>(current);
        merged.putAll(changes);
        return merged;
    }

    private static Set<String> keys(List<FormSchema.Field> fields) { return fields.stream().map(FormSchema.Field::key).collect(Collectors.toSet()); }

    private static DomainException notEditable() {
        return new DomainException(ErrorCode.TASK_FIELD_NOT_EDITABLE, "Only fields granted to the current node can be filled");
    }

    private static DomainException conflict() {
        return new DomainException(ErrorCode.TASK_FIELD_CHANGE_CONFLICT, "The change would clear or invalidate content outside the granted fields");
    }
}
