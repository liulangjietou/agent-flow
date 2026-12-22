package io.agentflow.form;

import io.agentflow.common.DomainException;
import io.agentflow.definition.ConditionParser;
import io.agentflow.definition.DefinitionModels.EvaluationContext;
import io.agentflow.form.FieldCalculation.Operation;
import io.agentflow.form.FormSchema.Field;
import io.agentflow.form.FormSchema.FieldType;
import io.agentflow.form.FormSchema.Option;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 多选、组织字段、显示条件与自动计算的契约。
 * @author owlzhangfq@gmail.com
 */
class FormRulesTest {
    private static final String PERSON = "11111111-1111-1111-1111-111111111111";

    @Test
    void rowsAndTotalsAreCalculatedByTheServerWithExactDecimals() {
        var schema = schema(
                table("items", number("price"), number("quantity"), calculated("line", Operation.MULTIPLY, 2, "price", "quantity")),
                number("shipping"), calculated("total", Operation.SUM, null, "items.line", "shipping"));

        var saved = schema.validateSubmission(Map.of("shipping", "0.10", "total", "999",
                "items", List.of(Map.of("price", "33.335", "quantity", "3", "line", "1"), Map.of("price", "10"))));

        assertThat(saved.get("total")).isEqualTo("100.11");
        assertThat(((List<?>) saved.get("items")).get(0)).isEqualTo(Map.of("price", "33.335", "quantity", "3", "line", "100.01"));
        assertThat(((List<?>) saved.get("items")).get(1)).as("缺少数量时没有小计").isEqualTo(Map.of("price", "10"));
        assertThat(schema.validateDraft(Map.of("total", "999"))).as("没有任何来源时清除结果").isEmpty();
    }

    @Test
    void daysAreInclusiveAndBoundsStillApply() {
        var schema = schema(field("from", FieldType.DATE), field("to", FieldType.DATE), new Field("days", "天数", FieldType.NUMBER, true, null, null, "1", null,
                null, null, null, null, null, null, new FieldCalculation(Operation.DAYS, List.of("from", "to"), null)));
        assertThat(schema.validateSubmission(Map.of("from", "2028-02-28", "to", "2028-03-01")).get("days")).isEqualTo("3");
        assertThat(errors(schema, Map.of("from", "2028-03-01", "to", "2028-02-28"))).containsEntry("days", "BELOW_MINIMUM");
        assertThat(errors(schema, Map.of("from", "2028-03-01"))).containsEntry("days", "REQUIRED");
        assertThat(errors(schema, Map.of("from", "bad", "to", "2028-02-28"))).as("来源填错时报来源字段").containsEntry("from", "INVALID_DATE");
    }

    @Test
    void hiddenFieldsAreClearedNotRequiredAndCascade() {
        var schema = schema(select("kind", "TRAVEL", "OTHER"), conditional("city", true, "kind == \"TRAVEL\""), conditional("hotel", true, "city EXISTS"));
        assertThat(schema.validateSubmission(Map.of("kind", "OTHER", "city", "上海", "hotel", "甲"))).isEqualTo(Map.of("kind", "OTHER"));
        assertThat(errors(schema, Map.of("kind", "TRAVEL"))).isEqualTo(Map.of("city", "REQUIRED"));
        assertThat(schema.validateSubmission(Map.of("kind", "TRAVEL", "city", "上海", "hotel", "甲"))).hasSize(3);
    }

    @Test
    void rulesMayOnlyReferenceEarlierMatchingFields() {
        rejected(3, conditional("city", false, "later EXISTS"), number("later"));
        rejected(3, conditional("self", false, "self EXISTS"));
        rejected(3, calculated("total", Operation.SUM, null, "later"), number("later"));
        rejected(3, field("name", FieldType.TEXT), calculated("total", Operation.SUM, null, "name"));
        rejected(3, table("items", number("price")), calculated("total", Operation.MULTIPLY, null, "items.price", "items"));
        rejected(3, table("items", number("price"), conditional("note", false, "price EXISTS")));
        rejected(2, number("a"), calculated("total", Operation.SUM, null, "a"));
        rejected(2, field("owner", FieldType.PERSON));
        assertThatThrownBy(() -> new FieldCalculation(Operation.DAYS, List.of("a"), null)).isInstanceOf(DomainException.class);
    }

    @Test
    void totalsOfRestrictedFieldsMustStaySensitive() {
        var salary = new Field("salary", "薪资", FieldType.NUMBER, false, null, null, null, null, null, null, null, true, null);
        rejected(3, salary, calculated("total", Operation.SUM, null, "salary"));
        assertThat(schema(salary, new Field("total", "合计", FieldType.NUMBER, false, null, null, null, null, null, null, null, true, null, null,
                new FieldCalculation(Operation.SUM, List.of("salary"), null))).fields()).hasSize(2);
    }

    @Test
    void multipleChoiceAndOrganizationValuesAreValidated() {
        var tags = new Field("tags", "类别", FieldType.MULTI_SELECT, true, null, null, null, null, List.of(new Option("A", "甲"), new Option("B", "乙")));
        var schema = schema(tags, field("owner", FieldType.PERSON));
        assertThat(schema.validateSubmission(Map.of("tags", List.of("A", "B"), "owner", PERSON))).hasSize(2);
        assertThat(errors(schema, Map.of("tags", List.of()))).containsEntry("tags", "REQUIRED");
        assertThat(errors(schema, Map.of("tags", List.of("A", "A")))).containsEntry("tags", "INVALID_OPTION");
        assertThat(errors(schema, Map.of("tags", List.of("C")))).containsEntry("tags", "INVALID_OPTION");
        assertThat(errors(schema, Map.of("tags", "A"))).containsEntry("tags", "INVALID_TYPE");
        assertThat(errors(schema, Map.of("tags", List.of("A"), "owner", "张三"))).containsEntry("owner", "INVALID_REFERENCE");

        var condition = new ConditionParser().parse("tags IN [\"B\", \"A\"]", 2);
        schema.validateCondition(condition);
        assertThat(condition.evaluate(new EvaluationContext(Map.of("tags", List.of("B")), schema.fieldTypes()))).isTrue();
        assertThat(condition.evaluate(new EvaluationContext(Map.of(), schema.fieldTypes()))).isFalse();
        assertThatThrownBy(() -> schema.validateCondition(new ConditionParser().parse("tags IN [\"C\"]", 2))).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> schema.validateCondition(new ConditionParser().parse("owner == \"" + PERSON + "\"", 2))).isInstanceOf(DomainException.class);
    }

    @Test
    void largeOptionListsAreAcceptedUpToTheLimit() {
        assertThat(schema(select("city", codes(500))).fields()).hasSize(1);
        assertThatThrownBy(() -> select("city", codes(501))).isInstanceOf(DomainException.class);
    }

    @Test
    void restrictedProjectionDropsRulesThatNameRemovedFields() {
        var secret = new Field("secret", "内部", FieldType.TEXT, false, null, null, null, null, null, null, null, false, Map.of("review", FieldVisibility.HIDDEN));
        var schema = schema(secret, conditional("note", false, "secret EXISTS"));
        var view = FormFieldProjection.forNodes(schema, Map.of("secret", "x", "note", "说明"), Set.of("review"));
        assertThat(view.schema().fields()).extracting(Field::key).containsExactly("note");
        assertThat(view.schema().fields().get(0).visibleWhen()).isNull();
        assertThat(view.payload()).isEqualTo(Map.of("note", "说明"));
        assertThat(FormFieldProjection.forNodes(schema, Map.of(), Set.of("other")).schema()).isEqualTo(schema);
    }

    @Test
    void formsWithoutRulesKeepTheOriginalPayload() {
        var payload = new HashMap<String, Object>(); payload.put("price", null);
        assertThat(new FormSchema(1, List.of(number("price"))).validateDraft(payload)).isSameAs(payload);
    }

    private static void rejected(int version, Field... fields) {
        assertThatThrownBy(() -> new FormSchema(version, List.of(fields))).isInstanceOf(DomainException.class);
    }
    private static Map<String, String> errors(FormSchema schema, Map<String, Object> values) {
        try { schema.validateSubmission(values); return Map.of(); }
        catch (FormValidationException rejected) { return rejected.fieldErrors(); }
    }
    private static String[] codes(int count) {
        var codes = new ArrayList<String>(); for (int i = 0; i < count; i++) codes.add("C" + i); return codes.toArray(String[]::new);
    }
    private static FormSchema schema(Field... fields) { return new FormSchema(3, List.of(fields)); }
    private static Field field(String key, FieldType type) { return new Field(key, key, type, false, null, null, null, null, null); }
    private static Field number(String key) { return field(key, FieldType.NUMBER); }
    private static Field table(String key, Field... columns) { return new Field(key, key, FieldType.TABLE, false, null, null, null, null, null, List.of(columns), null); }
    private static Field select(String key, String... values) {
        return new Field(key, key, FieldType.SELECT, true, null, null, null, null, java.util.Arrays.stream(values).map(value -> new Option(value, value)).toList());
    }
    private static Field conditional(String key, boolean required, String condition) {
        return new Field(key, key, FieldType.TEXT, required, null, null, null, null, null, null, null, null, null, condition, null);
    }
    private static Field calculated(String key, Operation operation, Integer scale, String... operands) {
        return new Field(key, key, FieldType.NUMBER, false, null, null, null, null, null, null, null, null, null, null,
                new FieldCalculation(operation, List.of(operands), scale));
    }
}
