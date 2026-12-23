package io.agentflow.form;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.agentflow.common.ErrorCode;
import io.agentflow.common.DomainException;
import io.agentflow.definition.DefinitionModels;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 与流程定义共同发布的不可变表单契约；草稿允许缺项，提交要求必填完整。
 * @author owlzhangfq@gmail.com
 */
public record FormSchema(int schemaVersion, List<Field> fields) {
    public static final int CURRENT_VERSION = 3;
    /** 多选、组织字段、显示条件和自动计算从此版本开始支持。 */
    public static final int RULES_VERSION = 3;
    public static final int MAX_FIELDS = 100;
    public static final int MAX_PERMISSION_NODES = 200;
    public static final int MAX_NODE_ID_LENGTH = 128;
    public static final int MAX_TABLE_COLUMNS = 20;
    public static final int MAX_TABLE_ROWS = 100;
    public static final int DEFAULT_TABLE_ROWS = 50;
    public static final int MAX_TABLE_CELLS = 2000;
    public static final int MAX_TEXT_LENGTH = 10000;
    public static final int MAX_ATTACHMENTS = 10;
    public static final int MAX_OPTIONS = 500;
    private static final int MAX_CONDITION_LENGTH = 4000;
    private static final int MAX_LABEL_LENGTH = 128;
    private static final int MAX_HELP_LENGTH = 1000;
    private static final int MAX_NUMBER_LENGTH = 80;
    public static final int MAX_DECIMAL_PRECISION = 38;
    public static final int MAX_DECIMAL_SCALE = 18;
    private static final Pattern FIELD_KEY = Pattern.compile("[a-zA-Z][a-zA-Z0-9_]{0,63}");
    private static final Pattern DECIMAL = Pattern.compile("-?[0-9]+(?:\\.[0-9]+)?");
    private static final Pattern IDENTIFIER = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    private static final Set<String> RESERVED_FIELDS = Set.of("constructor", "prototype", "tenantId", "applicationId",
            "businessNo", "roundNo", "formData", "formFieldTypes", "lastAction");

    public FormSchema {
        if (schemaVersion < 1 || schemaVersion > CURRENT_VERSION || fields == null || fields.size() > MAX_FIELDS || fields.stream().anyMatch(java.util.Objects::isNull)) {
            throw invalid("Unsupported schema version or field collection");
        }
        fields = List.copyOf(fields);
        if (schemaVersion == 1 && fields.stream().anyMatch(field -> field.type() == FieldType.TABLE)) {
            throw invalid("Detail tables require schema version 2");
        }
        if (fields.stream().map(Field::key).distinct().count() != fields.size()) {
            throw invalid("Field keys must be unique");
        }
        if (schemaVersion < RULES_VERSION && requiresRulesVersion(fields)) {
            throw invalid("Multiple choice, organization fields, visibility conditions and calculations require schema version 3");
        }
        FormRules.check(fields, false);
    }

    private static boolean requiresRulesVersion(List<Field> fields) {
        return fields.stream().anyMatch(field -> field.hasRules() || field.type() == FieldType.MULTI_SELECT || field.type().organization()
                || field.columns() != null && requiresRulesVersion(field.columns()));
    }

    /**
     * 校验已经填写的值，不要求草稿包含全部必填字段。
     * 返回应保存的内容：条件不满足的字段被清除，自动计算以服务端结果为准；没有这些规则时原样返回。
     */
    public Map<String, Object> validateDraft(Map<String, Object> payload) { return validate(payload, false); }

    /** 提交时同时校验类型、范围、字段白名单和必填完整性，返回内容的含义与草稿校验一致。 */
    public Map<String, Object> validateSubmission(Map<String, Object> payload) { return validate(payload, true); }

    /** 流程授权给节点填写的字段，不论当前内容下是否适用。 */
    public List<Field> grantedFields(String nodeId) { return fields.stream().filter(field -> field.editableAt(nodeId)).toList(); }

    /** 当前内容下节点可以填写的字段，不含显示条件未满足的字段。 */
    public List<Field> editableFields(String nodeId, Map<String, Object> payload) {
        var inapplicable = FormRules.present(fields) ? FormRules.apply(fields, fieldTypes(), payload).inapplicable() : Set.<String>of();
        return grantedFields(nodeId).stream().filter(field -> !inapplicable.contains(field.key())).toList();
    }

    /** 审批节点填写已授权字段后应保存的完整内容。 */
    public Map<String, Object> fillAtNode(String nodeId, Map<String, Object> current, Map<String, Object> changes) {
        return FieldFilling.fill(this, nodeId, current, changes);
    }

    /** 节点拟修改内容应用显示条件和自动计算后的结果，不校验、不保存；供保存前判断哪些字段适用。 */
    public Map<String, Object> proposeAtNode(String nodeId, Map<String, Object> current, Map<String, Object> changes) {
        return FieldFilling.propose(this, nodeId, current, changes);
    }

    /** 每个字段的显示条件和自动计算直接或间接依赖的顶层字段，不含自身。 */
    public Map<String, Set<String>> dependencies() { return FormRules.dependencies(fields); }

    /** 返回领域求值器与引擎共同使用的可信类型映射。 */
    public Map<String, String> fieldTypes() {
        Map<String, String> types = new LinkedHashMap<>();
        fields.forEach(field -> types.put(field.key(), field.type().name()));
        return Map.copyOf(types);
    }

    /** 校验条件仅引用存在的字段，并且运算符和字面量符合字段类型。 */
    public void validateCondition(DefinitionModels.ConditionAst ast) { validateCondition(fields, ast); }

    static void validateCondition(List<Field> fields, DefinitionModels.ConditionAst ast) {
        if (ast instanceof DefinitionModels.Logical logical) {
            logical.terms().forEach(term -> validateCondition(fields, term));
            return;
        }
        if (ast instanceof DefinitionModels.Negation negation) { validateCondition(fields, negation.term()); return; }
        if (ast instanceof DefinitionModels.Membership membership) {
            Field field = fields.stream().filter(candidate -> candidate.key().equals(membership.field())).findFirst()
                    .orElseThrow(() -> new DomainException(ErrorCode.INVALID_CONDITION, "Condition field is not declared in the form schema"));
            if (field.type() != FieldType.SELECT && field.type() != FieldType.MULTI_SELECT) throw new DomainException(ErrorCode.INVALID_CONDITION, "Membership requires a select field");
            if (!membership.literals().stream().allMatch(field::hasOption)) {
                throw new DomainException(ErrorCode.INVALID_CONDITION, "Condition literal does not match the field type");
            }
            return;
        }
        DefinitionModels.Comparison comparison = (DefinitionModels.Comparison) ast;
        Field field = fields.stream().filter(candidate -> candidate.key().equals(comparison.field())).findFirst()
                .orElseThrow(() -> new DomainException(ErrorCode.INVALID_CONDITION, "Condition field is not declared in the form schema"));
        if (comparison.operator() == DefinitionModels.Operator.EXISTS || comparison.operator() == DefinitionModels.Operator.NOT_EXISTS) return;
        if (field.type().presenceOnly()) {
            throw new DomainException(ErrorCode.INVALID_CONDITION, "Structured fields only support presence conditions");
        }
        if (field.type() != FieldType.NUMBER && field.type() != FieldType.DATE
                && comparison.operator() != DefinitionModels.Operator.EQ && comparison.operator() != DefinitionModels.Operator.NE) {
            throw new DomainException(ErrorCode.INVALID_CONDITION, "Condition operator does not match the field type");
        }
        Object literal = comparison.literal();
        if (field.type() == FieldType.BOOLEAN) {
            if (!"true".equals(literal) && !"false".equals(literal)) {
                throw new DomainException(ErrorCode.INVALID_CONDITION, "Boolean condition literal must be true or false");
            }
            literal = Boolean.valueOf(comparison.literal());
        }
        // 分支阈值允许落在表单数值区间之外；但类型、精度和枚举值必须正确。
        if (field.valueError(literal, false) != null) {
            throw new DomainException(ErrorCode.INVALID_CONDITION, "Condition literal does not match the field type");
        }
    }

    private Map<String, Object> validate(Map<String, Object> payload, boolean submitted) {
        Map<String, Object> values = payload == null ? Map.of() : payload;
        Set<String> inapplicable = Set.of();
        if (FormRules.present(fields)) {
            var applied = FormRules.apply(fields, fieldTypes(), values);
            values = applied.values(); inapplicable = applied.inapplicable();
        }
        Map<String, String> errors = new LinkedHashMap<>();
        Set<String> keys = fieldTypes().keySet();
        values.keySet().forEach(key -> { if (!keys.contains(key)) errors.put(key, "UNKNOWN_FIELD"); });
        long tableCells = 0;
        for (Field field : fields) {
            if (inapplicable.contains(field.key())) continue;
            Object value = values.get(field.key());
            if (field.type() == FieldType.TABLE && value instanceof List<?> rows) {
                tableCells += (long) rows.size() * field.columns().size();
                if (tableCells > MAX_TABLE_CELLS) { errors.put(field.key(), "TOO_MANY_CELLS"); continue; }
            }
            validateField(field, value, submitted, field.key(), errors);
        }
        if (!errors.isEmpty()) throw new FormValidationException(errors);
        return values;
    }

    private static void validateField(Field field, Object value, boolean submitted, String path, Map<String, String> errors) {
        if (empty(value, field.type())) {
            if (submitted && field.required()) errors.put(path, "REQUIRED");
            return;
        }
        if (field.type() != FieldType.TABLE) {
            String error = field.valueError(value, true);
            if (error != null) errors.put(path, error);
            return;
        }
        if (!(value instanceof List<?> rows)) { errors.put(path, "INVALID_TYPE"); return; }
        if (rows.size() > field.rowLimit()) { errors.put(path, "TOO_MANY_ROWS"); return; }
        Set<String> keys = field.columns().stream().map(Field::key).collect(java.util.stream.Collectors.toSet());
        for (int index = 0; index < rows.size(); index++) {
            String rowPath = path + "[" + index + "]";
            if (!(rows.get(index) instanceof Map<?, ?> row)) { errors.put(rowPath, "INVALID_TYPE"); continue; }
            row.keySet().forEach(key -> { if (!keys.contains(key)) errors.put(rowPath + "." + key, "UNKNOWN_FIELD"); });
            for (Field column : field.columns()) validateField(column, row.get(column.key()), submitted, rowPath + "." + column.key(), errors);
        }
    }

    /** 未填写和显式清空等价；false 与十进制字符串 0 都不是空值。 */
    public static boolean empty(Object value, FieldType type) {
        if (type.collection()) return value == null || value instanceof List<?> rows && rows.isEmpty();
        return value == null || value instanceof String text && (text.isEmpty()
                || (type == FieldType.TEXT || type == FieldType.TEXTAREA) && text.isBlank());
    }

    /** 解析规范十进制字符串，拒绝指数、空白和超出平台精度的值，保留原字符串表示。 */
    public static BigDecimal decimal(String value) {
        if (value == null || value.length() > MAX_NUMBER_LENGTH || !DECIMAL.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid canonical decimal");
        }
        BigDecimal number = new BigDecimal(value);
        if (number.precision() > MAX_DECIMAL_PRECISION || number.scale() > MAX_DECIMAL_SCALE) {
            throw new IllegalArgumentException("Decimal precision or scale exceeded");
        }
        return number;
    }

    private static boolean validDate(String value) {
        if (!DATE.matcher(value).matches()) return false;
        try { return LocalDate.parse(value).getYear() > 0; }
        catch (DateTimeParseException exception) { return false; }
    }

    private static DomainException invalid(String message) { return new DomainException(ErrorCode.INVALID_FORM_SCHEMA, message); }

    /**
     * 基础输入与一层重复明细；明细列使用基础类型。人员和部门保存组织目录标识，是否有效由提交用例核对。
     * @author owlzhangfq@gmail.com
     */
    public enum FieldType {
        TEXT, TEXTAREA, NUMBER, DATE, SELECT, BOOLEAN, TABLE, ATTACHMENT, MULTI_SELECT, PERSON, DEPARTMENT;

        /** 值为列表的类型，空列表等价于未填写。 */
        public boolean collection() { return this == TABLE || this == ATTACHMENT || this == MULTI_SELECT; }
        /** 值来自组织目录。 */
        public boolean organization() { return this == PERSON || this == DEPARTMENT; }
        /** 条件只能判断是否已填写，不能与字面量比较。 */
        public boolean presenceOnly() { return collection() || organization(); }
    }

    /**
     * 不可变字段定义，不包含客户端脚本或动态表达式。
     * @author owlzhangfq@gmail.com
     */
    public record Field(String key, String label, FieldType type, boolean required, String helpText,
                        Integer maxLength, String minimum, String maximum, List<Option> options,
                        List<Field> columns, Integer maxRows, Boolean sensitive, Map<String, FieldVisibility> nodeAccess,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String visibleWhen,
                        @JsonInclude(JsonInclude.Include.NON_NULL) FieldCalculation calculation) {
        /** 兼容没有显示条件和自动计算的字段。 */
        public Field(String key, String label, FieldType type, boolean required, String helpText,
                     Integer maxLength, String minimum, String maximum, List<Option> options, List<Field> columns, Integer maxRows,
                     Boolean sensitive, Map<String, FieldVisibility> nodeAccess) {
            this(key, label, type, required, helpText, maxLength, minimum, maximum, options, columns, maxRows, sensitive, nodeAccess, null, null);
        }
        /** 兼容未配置字段权限的既有表单与历史快照。 */
        public Field(String key, String label, FieldType type, boolean required, String helpText,
                     Integer maxLength, String minimum, String maximum, List<Option> options, List<Field> columns, Integer maxRows) {
            this(key, label, type, required, helpText, maxLength, minimum, maximum, options, columns, maxRows, null, null);
        }
        /** 兼容原六类字段的构造契约，不为旧快照添加明细配置。 */
        public Field(String key, String label, FieldType type, boolean required, String helpText,
                     Integer maxLength, String minimum, String maximum, List<Option> options) {
            this(key, label, type, required, helpText, maxLength, minimum, maximum, options, null, null);
        }

        public Field {
            if (key == null || !FIELD_KEY.matcher(key).matches() || RESERVED_FIELDS.contains(key)
                    || label == null || label.isBlank() || label.length() > MAX_LABEL_LENGTH || type == null
                    || helpText != null && helpText.length() > MAX_HELP_LENGTH) {
                throw invalid("Field key, label, type or help text is invalid");
            }
            if (maxLength != null && (type != FieldType.TEXT && type != FieldType.TEXTAREA
                    || maxLength < 1 || maxLength > MAX_TEXT_LENGTH)) throw invalid("Text maximum length is invalid");
            if ((minimum != null || maximum != null) && type != FieldType.NUMBER) throw invalid("Only number fields have numeric bounds");
            try {
                BigDecimal min = minimum == null ? null : decimal(minimum);
                BigDecimal max = maximum == null ? null : decimal(maximum);
                if (min != null && max != null && min.compareTo(max) > 0) throw invalid("Minimum exceeds maximum");
            } catch (IllegalArgumentException exception) { throw invalid("Numeric bounds must be canonical decimal strings"); }
            if (visibleWhen != null && (visibleWhen.isBlank() || visibleWhen.length() > MAX_CONDITION_LENGTH)) throw invalid("Visibility condition length is invalid");
            if (type == FieldType.SELECT || type == FieldType.MULTI_SELECT) {
                if (options == null || options.isEmpty() || options.size() > MAX_OPTIONS || options.stream().anyMatch(java.util.Objects::isNull)
                        || options.stream().map(Option::value).distinct().count() != options.size()) {
                    throw invalid("Select options must be nonempty and unique");
                }
            } else if (options != null && !options.isEmpty()) throw invalid("Only select fields can declare options");
            options = options == null ? null : List.copyOf(options);
            if (type == FieldType.TABLE) {
                if (columns == null || columns.isEmpty() || columns.size() > MAX_TABLE_COLUMNS
                        || columns.stream().anyMatch(java.util.Objects::isNull)
                        || columns.stream().anyMatch(column -> column.type() == FieldType.TABLE)
                        || columns.stream().map(Field::key).distinct().count() != columns.size()) {
                    throw invalid("Detail columns must be nonempty, flat and unique");
                }
                if (columns.stream().anyMatch(column -> column.nodeAccess() != null && column.nodeAccess().containsValue(FieldVisibility.EDITABLE))) {
                    throw invalid("Editing is granted to the whole detail table, not to single columns");
                }
                if (maxRows != null && (maxRows < 1 || maxRows > MAX_TABLE_ROWS)) throw invalid("Detail row limit is invalid");
            } else if (columns != null || maxRows != null) {
                throw invalid("Only detail tables can declare columns or row limits");
            }
            columns = columns == null ? null : List.copyOf(columns);
            if (nodeAccess != null) {
                if (nodeAccess.size() > MAX_PERMISSION_NODES || nodeAccess.entrySet().stream().anyMatch(entry -> entry.getKey() == null
                        || entry.getKey().isBlank() || entry.getKey().length() > MAX_NODE_ID_LENGTH || entry.getValue() == null)) {
                    throw invalid("Field permissions must reference bounded node identifiers and visibility values");
                }
                nodeAccess = Map.copyOf(nodeAccess);
            }
        }

        /** 是否受显示条件或自动计算控制。 */
        public boolean hasRules() { return visibleWhen != null || calculation != null; }

        /** 只读展示副本不携带规则，规则引用的字段可能已按权限移除。 */
        public Field withoutRules() {
            if (!hasRules() && (columns == null || columns.stream().noneMatch(Field::hasRules))) return this;
            return new Field(key, label, type, required, helpText, maxLength, minimum, maximum, options,
                    columns == null ? null : columns.stream().map(Field::withoutRules).toList(), maxRows, sensitive, nodeAccess);
        }

        /** 单独展示给办理人的副本：去掉引用其他字段的规则，明细行内计算只依赖本行，予以保留。 */
        public Field standalone() {
            if (!hasRules()) return this;
            return new Field(key, label, type, required, helpText, maxLength, minimum, maximum, options, columns, maxRows, sensitive, nodeAccess);
        }

        /** 只看节点的明确授权，默认权限始终不可编辑。 */
        public boolean editableAt(String nodeId) { return nodeAccess != null && nodeAccess.get(nodeId) == FieldVisibility.EDITABLE; }

        /**
         * 是否支持在审批节点编辑：计算结果由系统产生，附件需要独立上传授权，
         * 明细的列若对该节点受限，整表保存会丢失其看不到的内容。
         */
        public boolean canBeEditedAt(String nodeId) {
            return calculation == null && type != FieldType.ATTACHMENT && (columns == null || columns.stream()
                    .allMatch(column -> column.type() != FieldType.ATTACHMENT && !column.visibility(Set.of(nodeId)).restrictsReading()));
        }

        private boolean hasOption(Object value) { return options.stream().anyMatch(option -> option.value().equals(value)); }

        /** 多个节点取更严格的可见性；无节点身份不能凭管理员角色绕过限制。 */
        public FieldVisibility visibility(Set<String> nodes) {
            FieldVisibility fallback = Boolean.TRUE.equals(sensitive) ? FieldVisibility.MASKED : FieldVisibility.READ_ONLY;
            if (nodeAccess == null || nodeAccess.isEmpty()) return fallback;
            if (nodes.isEmpty()) return nodeAccess.values().stream().reduce(fallback, FieldVisibility::stricter);
            return nodes.stream().map(node -> nodeAccess.getOrDefault(node, fallback))
                    .reduce(FieldVisibility.READ_ONLY, FieldVisibility::stricter);
        }

        /** 公共摘要和索引不能间接暴露任一节点受限的字段。 */
        public boolean restricted() {
            return Boolean.TRUE.equals(sensitive) || nodeAccess != null && nodeAccess.values().stream().anyMatch(FieldVisibility::restrictsReading)
                    || columns != null && columns.stream().anyMatch(Field::restricted);
        }

        /** 缺省上限仅在使用时解释，读取旧快照不补写默认配置。 */
        public int rowLimit() { return maxRows == null ? DEFAULT_TABLE_ROWS : maxRows; }

        String valueError(Object value, boolean checkBounds) {
            if (type == FieldType.ATTACHMENT) {
                if (!(value instanceof List<?> ids) || ids.stream().anyMatch(id -> !(id instanceof String text)
                        || !IDENTIFIER.matcher(text).matches())) return "INVALID_ATTACHMENT";
                if (ids.size() > MAX_ATTACHMENTS) return "TOO_MANY_ATTACHMENTS";
                return ids.stream().distinct().count() == ids.size() ? null : "DUPLICATE_ATTACHMENT";
            }
            if (type == FieldType.MULTI_SELECT) {
                if (!(value instanceof List<?> selected)) return "INVALID_TYPE";
                return selected.stream().distinct().count() == selected.size() && selected.stream().allMatch(this::hasOption) ? null : "INVALID_OPTION";
            }
            if (type == FieldType.BOOLEAN) return value instanceof Boolean ? null : "INVALID_TYPE";
            if (!(value instanceof String text)) return "INVALID_TYPE";
            return switch (type) {
                case TEXT, TEXTAREA -> text.codePointCount(0, text.length()) > (maxLength == null ? MAX_TEXT_LENGTH : maxLength) ? "TOO_LONG" : null;
                case DATE -> validDate(text) ? null : "INVALID_DATE";
                case SELECT -> hasOption(text) ? null : "INVALID_OPTION";
                case PERSON, DEPARTMENT -> IDENTIFIER.matcher(text).matches() ? null : "INVALID_REFERENCE";
                case NUMBER -> numberError(text, checkBounds);
                case BOOLEAN, TABLE, ATTACHMENT, MULTI_SELECT -> throw new IllegalStateException("Structured values handled before text fields");
            };
        }

        private String numberError(String text, boolean checkBounds) {
            BigDecimal number;
            try { number = decimal(text); }
            catch (IllegalArgumentException exception) { return "INVALID_NUMBER"; }
            if (checkBounds && minimum != null && number.compareTo(decimal(minimum)) < 0) return "BELOW_MINIMUM";
            if (checkBounds && maximum != null && number.compareTo(decimal(maximum)) > 0) return "ABOVE_MAXIMUM";
            return null;
        }
    }

    /**
     * 下拉框保存稳定 value，label 仅用于当前版本展示。
     * @author owlzhangfq@gmail.com
     */
    public record Option(String value, String label) {
        public Option {
            if (value == null || value.isBlank() || value.length() > MAX_LABEL_LENGTH || label == null || label.isBlank() || label.length() > MAX_LABEL_LENGTH) {
                throw invalid("Select option value or label is invalid");
            }
        }
    }
}
