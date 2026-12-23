package io.agentflow.form;

import io.agentflow.common.DomainException;
import io.agentflow.definition.DefinitionModels.Edge;
import io.agentflow.definition.DefinitionModels.Graph;
import io.agentflow.definition.DefinitionModels.Node;
import io.agentflow.definition.DefinitionModels.NodeType;
import io.agentflow.definition.DefinitionValidator;
import io.agentflow.form.FormSchema.Field;
import io.agentflow.form.FormSchema.FieldType;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 审批节点填写已授权字段的规则。
 * @author owlzhangfq@gmail.com
 */
class FieldFillingTest {
    private static final Map<String, FieldVisibility> FINANCE = Map.of("finance", FieldVisibility.EDITABLE);

    @Test
    void onlyGrantedFieldsAreMergedAndCalculatedResultsFollow() {
        var schema = schema(number("claimed", null, null), number("approved", FINANCE, null),
                number("gap", null, new FieldCalculation(FieldCalculation.Operation.SUBTRACT, List.of("claimed", "approved"), null)));
        Map<String, Object> current = Map.of("claimed", "100");
        assertThat(schema.fillAtNode("finance", current, Map.of("approved", "80"))).isEqualTo(Map.of("claimed", "100", "approved", "80", "gap", "20"));
        rejects(schema, "finance", current, Map.of("claimed", "1"), "TASK_FIELD_NOT_EDITABLE");
        rejects(schema, "finance", current, Map.of("gap", "1"), "TASK_FIELD_NOT_EDITABLE");
        rejects(schema, "manager", current, Map.of("approved", "80"), "TASK_FIELD_NOT_EDITABLE");
        rejects(schema, "finance", current, Map.of(), "TASK_FIELD_NOT_EDITABLE");
        assertThatThrownBy(() -> schema.fillAtNode("finance", current, Map.of("approved", "abc")))
                .isInstanceOfSatisfying(FormValidationException.class, error -> assertThat(error.fieldErrors()).containsExactly(Map.entry("approved", "INVALID_NUMBER")));
        var cleared = new HashMap<String, Object>(); cleared.put("approved", null);
        assertThat(schema.fillAtNode("finance", Map.of("claimed", "100", "approved", "80", "gap", "20"), cleared).get("gap")).isNull();
    }

    @Test
    void changesThatClearOrInvalidateOtherContentAreRejectedWithoutNamingTheField() {
        var schema = schema(number("approved", FINANCE, null), field("reason", FieldType.TEXT, true, null, "approved > \"10\""),
                field("note", FieldType.TEXT, false, FINANCE, "approved > \"10\""));
        Map<String, Object> current = Map.of("approved", "20", "reason", "原因");
        rejects(schema, "finance", current, Map.of("approved", "5"), "TASK_FIELD_CHANGE_CONFLICT");
        rejects(schema, "finance", Map.of("approved", "5"), Map.of("approved", "20"), "TASK_FIELD_CHANGE_CONFLICT");
        assertThat(schema.editableFields("finance", Map.of("approved", "5"))).extracting(Field::key).containsExactly("approved");
        assertThat(schema.editableFields("finance", current)).extracting(Field::key).containsExactly("approved", "note");
    }

    @Test
    void grantedConditionalFieldsAreCheckedAgainstTheProposedContent() {
        var schema = schema(number("approved", FINANCE, null), field("reason", FieldType.TEXT, true, FINANCE, "approved > \"10\""));
        Map<String, Object> small = Map.of("approved", "5"), large = Map.of("approved", "20", "reason", "原因");
        assertThat(schema.fillAtNode("finance", small, Map.of("approved", "20", "reason", "原因"))).isEqualTo(large);
        // 漏填说明时指出可以修正的字段，而不是笼统冲突。
        assertThatThrownBy(() -> schema.fillAtNode("finance", small, Map.of("approved", "20")))
                .isInstanceOfSatisfying(FormValidationException.class, error -> assertThat(error.fieldErrors()).containsExactly(Map.entry("reason", "REQUIRED")));
        assertThat(schema.fillAtNode("finance", small, Map.of("approved", "10"))).isEqualTo(Map.of("approved", "10"));
        assertThat(schema.fillAtNode("finance", large, Map.of("approved", "5"))).isEqualTo(small);
        // 修改后仍不适用的字段不能带着内容提交。
        rejects(schema, "finance", small, Map.of("approved", "8", "reason", "原因"), "TASK_FIELD_NOT_EDITABLE");
        rejects(schema, "finance", small, Map.of("reason", "原因"), "TASK_FIELD_NOT_EDITABLE");
        rejects(schema, "manager", small, Map.of("approved", "20", "reason", "原因"), "TASK_FIELD_NOT_EDITABLE");
    }

    @Test
    void linkedChangesNeverRewriteFieldsOutsideTheGrant() {
        var schema = schema(number("approved", FINANCE, null), field("reason", FieldType.TEXT, true, FINANCE, "approved > \"10\""),
                field("owner", FieldType.TEXT, false, null, "approved > \"10\""));
        Map<String, Object> current = Map.of("approved", "20", "reason", "原因", "owner", "张三");
        rejects(schema, "finance", current, Map.of("approved", "5"), "TASK_FIELD_CHANGE_CONFLICT");
        rejects(schema, "finance", Map.of("approved", "5"), Map.of("approved", "20", "reason", "原因", "owner", "李四"), "TASK_FIELD_NOT_EDITABLE");
    }

    @Test
    void chainedConditionsAndCalculatedThresholdsUseTheProposedContent() {
        var schema = schema(number("claimed", null, null), number("approved", FINANCE, null),
                number("gap", null, new FieldCalculation(FieldCalculation.Operation.SUBTRACT, List.of("claimed", "approved"), null)),
                field("reason", FieldType.TEXT, true, FINANCE, "gap > \"10\""), field("detail", FieldType.TEXT, true, FINANCE, "reason exists"));
        Map<String, Object> current = Map.of("claimed", "100", "approved", "95", "gap", "5");
        assertThat(schema.fillAtNode("finance", current, Map.of("approved", "60", "reason", "核减", "detail", "超标")))
                .isEqualTo(Map.of("claimed", "100", "approved", "60", "gap", "40", "reason", "核减", "detail", "超标"));
        assertThatThrownBy(() -> schema.fillAtNode("finance", current, Map.of("approved", "60", "reason", "核减")))
                .isInstanceOfSatisfying(FormValidationException.class, error -> assertThat(error.fieldErrors()).containsExactly(Map.entry("detail", "REQUIRED")));
    }

    @Test
    void editableFieldsStayReadableAndOnlyAtTheGrantedNode() {
        var sensitive = new Field("salary", "薪资", FieldType.NUMBER, false, null, null, null, null, null, null, null, true, FINANCE);
        assertThat(sensitive.visibility(Set.of("finance"))).isEqualTo(FieldVisibility.READ_ONLY);
        assertThat(sensitive.visibility(Set.of("manager"))).isEqualTo(FieldVisibility.MASKED);
        assertThat(sensitive.visibility(Set.of())).isEqualTo(FieldVisibility.MASKED);
        assertThat(number("approved", FINANCE, null).restricted()).isFalse();
    }

    @Test
    void publicationRejectsGrantsThatCannotWork() {
        assertThat(errors(number("ok", FINANCE, null))).isEmpty();
        assertThat(errors(number("start", Map.of("copy", FieldVisibility.EDITABLE), null))).contains("FIELD_EDIT_UNSUPPORTED:start:copy");
        assertThat(errors(number("a", null, null), number("sum", FINANCE, new FieldCalculation(FieldCalculation.Operation.SUM, List.of("a"), null))))
                .contains("FIELD_EDIT_UNSUPPORTED:sum:finance");
        assertThat(errors(field("file", FieldType.ATTACHMENT, false, FINANCE, null))).contains("FIELD_EDIT_UNSUPPORTED:file:finance");
        assertThat(errors(field("owner", FieldType.PERSON, true, FINANCE, null))).contains("FIELD_EDIT_UNSUPPORTED:owner:finance");
        assertThat(errors(table(FINANCE, number("price", Map.of("finance", FieldVisibility.HIDDEN), null)))).contains("FIELD_EDIT_UNSUPPORTED:rows:finance");
        assertThatThrownBy(() -> table(null, number("price", FINANCE, null))).isInstanceOfSatisfying(DomainException.class,
                error -> assertThat(error.code()).isEqualTo("INVALID_FORM_SCHEMA"));
        assertThat(errors(table(FINANCE, number("price", null, null)))).isEmpty();
    }

    private static List<String> errors(Field... fields) {
        boolean owner = Arrays.stream(fields).anyMatch(field -> field.key().equals("owner"));
        var graph = new Graph(List.of(new Node("start", "开始", NodeType.START, Map.of()),
                new Node("finance", "财务审批", NodeType.USER_TASK, Map.of("assigneeRule", owner ? "field:owner:PERSON" : "user:finance")),
                new Node("copy", "抄送", NodeType.COPY, Map.of("recipientRule", "user:bob")), new Node("end", "结束", NodeType.END, Map.of())),
                List.of(new Edge("e1", "start", "finance", ""), new Edge("e2", "finance", "copy", ""), new Edge("e3", "copy", "end", "")));
        return new DefinitionValidator().validate(graph, schema(fields));
    }
    private static void rejects(FormSchema schema, String node, Map<String, Object> current, Map<String, Object> changes, String code) {
        assertThatThrownBy(() -> schema.fillAtNode(node, current, changes)).isInstanceOfSatisfying(DomainException.class, error -> {
            assertThat(error.code()).isEqualTo(code);
            assertThat(error.getMessage()).doesNotContain("reason");
        });
    }
    private static FormSchema schema(Field... fields) { return new FormSchema(3, List.of(fields)); }
    private static Field number(String key, Map<String, FieldVisibility> access, FieldCalculation calculation) {
        return new Field(key, key, FieldType.NUMBER, false, null, null, null, null, null, null, null, null, access, null, calculation);
    }
    private static Field field(String key, FieldType type, boolean required, Map<String, FieldVisibility> access, String visibleWhen) {
        return new Field(key, key, type, required, null, null, null, null, null, null, null, null, access, visibleWhen, null);
    }
    private static Field table(Map<String, FieldVisibility> access, Field column) {
        return new Field("rows", "明细", FieldType.TABLE, false, null, null, null, null, null, List.of(column), null, null, access);
    }
}
