package io.agentflow.form;

import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import io.agentflow.definition.ConditionFields;
import io.agentflow.definition.ConditionParser;
import io.agentflow.definition.DefinitionModels.ConditionAst;
import io.agentflow.definition.DefinitionModels.EvaluationContext;
import io.agentflow.form.FormSchema.Field;
import io.agentflow.form.FormSchema.FieldType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 显示条件和自动计算只引用排在前面的字段，因此按字段顺序处理一遍即可得到结果，不会循环。
 * @author owlzhangfq@gmail.com
 */
final class FormRules {
    static final int CONDITION_VERSION = 2;

    private FormRules() { }

    static boolean present(List<Field> fields) {
        return fields.stream().anyMatch(field -> field.hasRules() || field.columns() != null && present(field.columns()));
    }

    /** 发布前确认每项引用存在、在前面且类型相符；明细列只允许同一行内的计算。 */
    static void check(List<Field> fields, boolean columns) {
        for (int index = 0; index < fields.size(); index++) {
            var field = fields.get(index);
            var earlier = fields.subList(0, index);
            if (field.visibleWhen() != null) {
                if (columns) throw invalid(field, "Detail columns do not support visibility conditions");
                try { FormSchema.validateCondition(earlier, condition(field)); }
                catch (DomainException rejected) {
                    throw new DomainException(ErrorCode.INVALID_FORM_SCHEMA, "Visibility condition must use earlier fields and valid values (" + field.key() + ")", rejected);
                }
            }
            if (field.calculation() != null) checkCalculation(field, earlier);
            if (field.columns() != null) check(field.columns(), true);
        }
    }

    private static void checkCalculation(Field field, List<Field> earlier) {
        if (field.type() != FieldType.NUMBER) throw invalid(field, "Only number fields can be calculated");
        var calculation = field.calculation();
        var expected = calculation.operation() == FieldCalculation.Operation.DAYS ? FieldType.DATE : FieldType.NUMBER;
        for (String operand : calculation.operands()) {
            int separator = calculation.operation() == FieldCalculation.Operation.SUM ? operand.indexOf('.') : -1;
            var source = find(earlier, separator < 0 ? operand : operand.substring(0, separator));
            boolean restricted = source != null && source.restricted();
            if (source != null && separator >= 0) {
                source = source.columns() == null ? null : find(source.columns(), operand.substring(separator + 1));
            }
            if (source == null || source.type() != expected) throw invalid(field, "Calculation must reference earlier fields of a matching type");
            // 合计会间接暴露原值，敏感来源的结果必须同样标为敏感。
            if (restricted && !Boolean.TRUE.equals(field.sensitive())) throw invalid(field, "Calculation from restricted fields must be marked sensitive");
        }
    }

    /** 引用只能指向前面的字段，因此按顺序累加即可得到间接依赖。 */
    static Map<String, Set<String>> dependencies(List<Field> fields) {
        var result = new LinkedHashMap<String, Set<String>>();
        for (var field : fields) {
            var direct = new LinkedHashSet<String>();
            if (field.visibleWhen() != null) direct.addAll(ConditionFields.of(condition(field)));
            if (field.calculation() != null) field.calculation().operands().forEach(operand -> direct.add(operand.split("\\.", 2)[0]));
            var all = new LinkedHashSet<>(direct);
            direct.forEach(key -> all.addAll(result.getOrDefault(key, Set.of())));
            result.put(field.key(), all);
        }
        return result;
    }

    /** 清除不适用字段并重算结果；尚未填对的值按未填写处理，由字段校验另行报错。 */
    static Result apply(List<Field> fields, Map<String, String> types, Map<String, Object> payload) {
        var values = new LinkedHashMap<>(payload);
        var valid = new LinkedHashMap<String, Object>();
        var inapplicable = new LinkedHashSet<String>();
        for (var field : fields) {
            if (field.visibleWhen() != null && !condition(field).evaluate(new EvaluationContext(valid, types))) {
                inapplicable.add(field.key());
                values.remove(field.key());
                continue;
            }
            if (field.type() == FieldType.TABLE && present(field.columns()) && values.get(field.key()) instanceof List<?> rows) {
                values.put(field.key(), calculateRows(field.columns(), rows));
            }
            calculate(field, values, valid);
        }
        return new Result(values, inapplicable);
    }

    private static List<Object> calculateRows(List<Field> columns, List<?> rows) {
        var result = new ArrayList<Object>();
        for (Object item : rows) {
            if (!(item instanceof Map<?, ?> row)) { result.add(item); continue; }
            var values = new LinkedHashMap<String, Object>();
            row.forEach((key, value) -> values.put(String.valueOf(key), value));
            var valid = new LinkedHashMap<String, Object>();
            columns.forEach(column -> calculate(column, values, valid));
            result.add(values);
        }
        return result;
    }

    private static void calculate(Field field, Map<String, Object> values, Map<String, Object> valid) {
        if (field.calculation() != null) {
            Object result = field.calculation().evaluate(valid);
            if (result == null) values.remove(field.key()); else values.put(field.key(), result);
        }
        Object value = values.get(field.key());
        if (!FormSchema.empty(value, field.type()) && (field.type() == FieldType.TABLE || field.valueError(value, false) == null)) {
            valid.put(field.key(), value);
        }
    }

    private static ConditionAst condition(Field field) { return new ConditionParser().parse(field.visibleWhen(), CONDITION_VERSION); }

    private static Field find(List<Field> fields, String key) {
        return fields.stream().filter(field -> field.key().equals(key)).findFirst().orElse(null);
    }

    private static DomainException invalid(Field field, String message) {
        return new DomainException(ErrorCode.INVALID_FORM_SCHEMA, message + " (" + field.key() + ")");
    }

    /**
     * 规范后的填写内容，以及因条件不满足而不适用的字段。
     * @author owlzhangfq@gmail.com
     */
    record Result(Map<String, Object> values, Set<String> inapplicable) { }
}
