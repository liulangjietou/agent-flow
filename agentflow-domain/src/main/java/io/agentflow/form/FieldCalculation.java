package io.agentflow.form;

import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * 数字字段的固定计算方式，只能引用排在前面的字段，不接受脚本或任意表达式。
 * @author owlzhangfq@gmail.com
 */
public record FieldCalculation(Operation operation, List<String> operands, Integer scale) {
    public static final int MAX_OPERANDS = 20;

    public FieldCalculation {
        if (operation == null || operands == null || operands.stream().anyMatch(Objects::isNull)
                || operands.stream().distinct().count() != operands.size()
                || operands.size() < operation.minimumOperands || operands.size() > operation.maximumOperands
                || scale != null && (scale < 0 || scale > FormSchema.MAX_DECIMAL_SCALE)) {
            throw new DomainException(ErrorCode.INVALID_FORM_SCHEMA, "Calculation operation, operands or scale is invalid");
        }
        operands = List.copyOf(operands);
    }

    /** 合计忽略未填写项；其余计算缺任一项时没有结果，不用零代替缺失值。 */
    Object evaluate(Map<String, Object> values) {
        if (operation == Operation.SUM) {
            var numbers = operands.stream().flatMap(operand -> numbers(operand, values)).toList();
            return numbers.isEmpty() ? null : text(numbers.stream().reduce(BigDecimal.ZERO, BigDecimal::add));
        }
        if (operands.stream().anyMatch(operand -> values.get(operand) == null)) return null;
        if (operation == Operation.DAYS) {
            var start = LocalDate.parse((String) values.get(operands.get(0)));
            var end = LocalDate.parse((String) values.get(operands.get(1)));
            return text(BigDecimal.valueOf(ChronoUnit.DAYS.between(start, end) + 1));
        }
        var numbers = operands.stream().map(operand -> FormSchema.decimal((String) values.get(operand))).toList();
        return text(numbers.stream().reduce(operation == Operation.MULTIPLY ? BigDecimal::multiply : BigDecimal::subtract).orElseThrow());
    }

    /** 明细列写作“明细.列”，按每行取值；其他引用直接取本层字段。 */
    private static Stream<BigDecimal> numbers(String operand, Map<String, Object> values) {
        int separator = operand.indexOf('.');
        if (separator < 0) return Stream.ofNullable(values.get(operand)).map(value -> FormSchema.decimal((String) value));
        if (!(values.get(operand.substring(0, separator)) instanceof List<?> rows)) return Stream.empty();
        String column = operand.substring(separator + 1);
        return rows.stream().filter(Map.class::isInstance).map(row -> ((Map<?, ?>) row).get(column))
                .filter(FieldCalculation::numeric).map(value -> FormSchema.decimal((String) value));
    }

    private static boolean numeric(Object value) {
        if (!(value instanceof String text)) return false;
        try { FormSchema.decimal(text); return true; }
        catch (IllegalArgumentException invalid) { return false; }
    }

    /** 超出平台精度的结果原样返回，由数字字段校验统一报错。 */
    private String text(BigDecimal value) {
        return (scale == null ? value : value.setScale(scale, RoundingMode.HALF_UP)).toPlainString();
    }

    /**
     * DAYS 按自然日计算，起止两天都计入。
     * @author owlzhangfq@gmail.com
     */
    public enum Operation {
        SUM(1, MAX_OPERANDS), SUBTRACT(2, MAX_OPERANDS), MULTIPLY(2, MAX_OPERANDS), DAYS(2, 2);

        private final int minimumOperands;
        private final int maximumOperands;

        Operation(int minimumOperands, int maximumOperands) {
            this.minimumOperands = minimumOperands; this.maximumOperands = maximumOperands;
        }
    }
}
