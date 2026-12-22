package io.agentflow.definition;

import io.agentflow.common.ErrorCode;
import io.agentflow.common.DomainException;
import io.agentflow.form.FormSchema;
import io.agentflow.notification.NotificationTexts;

import java.math.BigDecimal;
import java.util.*;

/**
 * 流程定义上下文的领域模型，禁止依赖 Spring、Flowable 或脚本引擎。
 * @author owlzhangfq@gmail.com
 */
public final class DefinitionModels {
    private DefinitionModels() { }

    /**
     * 草稿状态。
     * @author owlzhangfq@gmail.com
     */
    public enum DraftStatus { DRAFT, PUBLISHED, ARCHIVED }
    /**
     * 节点类型。
     * @author owlzhangfq@gmail.com
     */
    public enum NodeType { START, END, USER_TASK, COPY, TIMER_WAIT, EVENT_WAIT, SUB_PROCESS, SERVICE_TASK, EXCLUSIVE_GATEWAY, PARALLEL_GATEWAY }

    /**
     * 单人、全员、任一人和比例审批；历史缺省节点保持单人办理。
     * @author owlzhangfq@gmail.com
     */
    public enum ApprovalMode { SINGLE, ALL, ANY, PERCENT }

    /**
     * 流程节点。
     * @author owlzhangfq@gmail.com
     */
    public record Node(String id, String name, NodeType type, Map<String, String> properties) {
        public Node {
            if (id == null || id.isBlank() || name == null || name.isBlank() || type == null) {
                throw new DomainException(ErrorCode.INVALID_NODE, "Node id, name and type are required");
            }
            properties = properties == null ? Map.of() : Map.copyOf(properties);
        }

        /** 入口已校验模式合法性，发布适配器直接读取领域语义。 */
        public ApprovalMode approvalMode() {
            return ApprovalMode.valueOf(properties.getOrDefault("approvalMode", ApprovalMode.SINGLE.name()));
        }

        /** 发布方式与比例共同构成不可分割的节点规则。 */
        public ApprovalPolicy approvalPolicy() { return ApprovalPolicy.fromProperties(properties); }
    }

    /**
     * 流程边。
     * @author owlzhangfq@gmail.com
     */
    public record Edge(String id, String source, String target, String condition, boolean defaultBranch, List<DiagramPoint> waypoints) {
        /** 历史连线未保存拐点，发布时使用确定的默认布局。 */
        public Edge(String id, String source, String target, String condition, boolean defaultBranch) {
            this(id, source, target, condition, defaultBranch, List.of());
        }

        public Edge(String id, String source, String target, String condition) {
            this(id, source, target, condition, false);
        }

        public Edge {
            if (id == null || id.isBlank() || source == null || source.isBlank() || target == null || target.isBlank()) {
                throw new DomainException(ErrorCode.INVALID_EDGE, "Edge id, source and target are required");
            }
            condition = condition == null ? "" : condition.trim();
            waypoints = waypoints == null ? List.of() : List.copyOf(waypoints);
        }
    }

    /**
     * 图形点只属于定义快照，不参与条件求值或审批决定。
     * @author owlzhangfq@gmail.com
     */
    public record DiagramPoint(Double x, Double y) { }

    /**
     * 不可变的流程图。
     * @author owlzhangfq@gmail.com
     */
    public record Graph(List<Node> nodes, List<Edge> edges, Integer conditionLanguageVersion, ApprovalRiskPolicy riskPolicy) {
        /** 旧图没有显式风险策略，不能给它补造默认风险等级。 */
        public Graph(List<Node> nodes, List<Edge> edges, Integer conditionLanguageVersion) { this(nodes, edges, conditionLanguageVersion, null); }
        /** 历史调用方使用 v1，不能因服务升级而改变文本含义。 */
        public Graph(List<Node> nodes, List<Edge> edges) { this(nodes, edges, 1); }
        public Graph {
            nodes = nodes == null ? List.of() : List.copyOf(nodes);
            edges = edges == null ? List.of() : List.copyOf(edges);
            conditionLanguageVersion = conditionLanguageVersion == null ? 1 : conditionLanguageVersion;
            if (conditionLanguageVersion != 1 && conditionLanguageVersion != 2) {
                throw new DomainException(ErrorCode.INVALID_CONDITION_VERSION, "Unsupported condition language version");
            }
        }
        /** 按标识查找节点。 */
        public Node node(String id) { return nodes.stream().filter(n -> n.id().equals(id)).findFirst().orElse(null); }
    }

    /**
     * 流程定义草稿聚合。
     * @author owlzhangfq@gmail.com
     */
    public static final class DefinitionDraft {
        private final UUID id;
        private final String tenantId;
        private final String key;
        private String name;
        private long version;
        private long revision;
        private DraftStatus status;
        private Graph graph;
        private FormSchema formSchema;
        private NotificationTexts notificationTexts;
        private boolean startEnabled = true;

        /** 创建新草稿。 */
        public static DefinitionDraft create(UUID id, String tenantId, String key, String name, Graph graph) {
            return create(id, tenantId, key, name, graph, null);
        }

        /** 新建携带表单契约的草稿，表单与流程图共同发布。 */
        public static DefinitionDraft create(UUID id, String tenantId, String key, String name, Graph graph, FormSchema formSchema) {
            return create(id, tenantId, key, name, graph, formSchema, NotificationTexts.EMPTY);
        }

        /** 通知配置与表单、流程图共同绑定到本草稿版本。 */
        public static DefinitionDraft create(UUID id, String tenantId, String key, String name, Graph graph,
                                             FormSchema formSchema, NotificationTexts notificationTexts) {
            if (id == null || tenantId == null || tenantId.isBlank() || key == null || key.isBlank()) {
                throw new DomainException(ErrorCode.INVALID_DEFINITION, "Definition id, tenant and key are required");
            }
            return new DefinitionDraft(id, tenantId, key, name, 0, 0, DraftStatus.DRAFT, graph, formSchema, notificationTexts);
        }

        /** 从持久化状态恢复草稿。 */
        public static DefinitionDraft restore(UUID id, String tenantId, String key, String name, long version,
                                               long revision, DraftStatus status, Graph graph) {
            return restore(id, tenantId, key, name, version, revision, status, graph, null);
        }

        /** 恢复当前记录自己的表单契约；旧记录保持无 schema 状态。 */
        public static DefinitionDraft restore(UUID id, String tenantId, String key, String name, long version,
                                              long revision, DraftStatus status, Graph graph, FormSchema formSchema) {
            return restore(id, tenantId, key, name, version, revision, status, graph, formSchema, NotificationTexts.EMPTY);
        }

        /** 恢复该版本自身文案；旧记录不读取后来变更的模板。 */
        public static DefinitionDraft restore(UUID id, String tenantId, String key, String name, long version,
                                              long revision, DraftStatus status, Graph graph, FormSchema formSchema,
                                              NotificationTexts notificationTexts) {
            return new DefinitionDraft(id, tenantId, key, name, version, revision, status, graph, formSchema, notificationTexts);
        }

        /** 恢复版本自己的发起开关，开关不改变已发布图和表单。 */
        public static DefinitionDraft restore(UUID id, String tenantId, String key, String name, long version,
                                              long revision, DraftStatus status, Graph graph, FormSchema formSchema,
                                              boolean startEnabled) {
            return restore(id, tenantId, key, name, version, revision, status, graph, formSchema,
                    NotificationTexts.EMPTY, startEnabled);
        }

        /** 恢复同一记录的通知配置与发起开关，不使用当前模板或默认文案替换。 */
        public static DefinitionDraft restore(UUID id, String tenantId, String key, String name, long version,
                                              long revision, DraftStatus status, Graph graph, FormSchema formSchema,
                                              NotificationTexts notificationTexts, boolean startEnabled) {
            DefinitionDraft draft = restore(id, tenantId, key, name, version, revision, status, graph, formSchema, notificationTexts);
            draft.startEnabled = startEnabled;
            return draft;
        }

        private DefinitionDraft(UUID id, String tenantId, String key, String name, long version, long revision,
                                DraftStatus status, Graph graph, FormSchema formSchema, NotificationTexts notificationTexts) {
            this.id = Objects.requireNonNull(id); this.tenantId = Objects.requireNonNull(tenantId);
            this.key = Objects.requireNonNull(key); this.name = Objects.requireNonNullElse(name, key);
            this.version = version; this.revision = revision; this.status = Objects.requireNonNull(status);
            this.graph = Objects.requireNonNull(graph);
            this.formSchema = formSchema;
            this.notificationTexts = Objects.requireNonNullElse(notificationTexts, NotificationTexts.EMPTY);
        }

        /** 更新草稿图并校验版本。 */
        public void update(String name, Graph graph, long expectedRevision) {
            update(name, graph, null, expectedRevision);
        }

        /** null 保留已有表单；显式空字段列表才将表单清空。 */
        public void update(String name, Graph graph, FormSchema formSchema, long expectedRevision) {
            update(name, graph, formSchema, null, expectedRevision);
        }

        /** 缺省配置保留旧值；显式空文案恢复平台提示，与草稿 revision 原子更新。 */
        public void update(String name, Graph graph, FormSchema formSchema, NotificationTexts notificationTexts, long expectedRevision) {
            ensureDraft(); ensureRevision(expectedRevision);
            Graph updatedGraph = Objects.requireNonNull(graph);
            if (formSchema != null) this.formSchema = formSchema;
            if (notificationTexts != null) this.notificationTexts = notificationTexts;
            this.name = Objects.requireNonNullElse(name, key); this.graph = updatedGraph; this.revision++;
        }

        /** 标记为已发布，发布后不可修改。 */
        public void publish(long expectedRevision, long nextVersion) {
            ensureDraft(); ensureRevision(expectedRevision);
            if (nextVersion <= version) {
                throw new DomainException(ErrorCode.INVALID_DEFINITION_VERSION, "Published version must increase");
            }
            this.status = DraftStatus.PUBLISHED; this.version = nextVersion; this.revision++;
        }

        /** 停用和恢复只修改发起开关；已发布内容、版本号和现有实例保持原样。 */
        public void changeAvailability(long expectedRevision, boolean enabled) {
            if (status != DraftStatus.PUBLISHED) {
                throw new DomainException(ErrorCode.DEFINITION_NOT_PUBLISHED, "Only published definitions can change availability");
            }
            ensureRevision(expectedRevision);
            if (startEnabled == enabled) {
                throw new DomainException(ErrorCode.DEFINITION_AVAILABILITY_UNCHANGED, "Definition already has the requested availability");
            }
            startEnabled = enabled;
            revision++;
        }

        /** 新发起入口复核当前状态，历史读取不受此开关限制。 */
        public void requireStartEnabled() {
            if (!startEnabled) throw new DomainException(ErrorCode.DEFINITION_DISABLED, "This process version is disabled for new starts");
        }

        private void ensureDraft() { if (status != DraftStatus.DRAFT) throw new DomainException(ErrorCode.DEFINITION_IMMUTABLE, "Published definition cannot be changed"); }
        private void ensureRevision(long expected) { if (revision != expected) throw new DomainException(ErrorCode.CONCURRENCY_CONFLICT, "Definition revision has changed"); }

        public UUID id() { return id; } public String tenantId() { return tenantId; } public String key() { return key; }
        public String name() { return name; } public long version() { return version; } public long revision() { return revision; }
        public FormSchema formSchema() { return formSchema; }
        public NotificationTexts notificationTexts() { return notificationTexts; }
        public boolean startEnabled() { return startEnabled; }
        public DraftStatus status() { return status; } public Graph graph() { return graph; }
    }

    /**
     * 条件运行上下文。
     * @author owlzhangfq@gmail.com
     */
    public record EvaluationContext(Map<String, Object> values, Map<String, String> fieldTypes) {
        public EvaluationContext(Map<String, Object> values) { this(values, null); }

        public EvaluationContext {
            // 未填写或已清空的表单值仍参与 EXISTS/NOT_EXISTS 判断，不能在构造上下文时拒绝 null。
            values = values == null ? Map.of() : Collections.unmodifiableMap(new HashMap<>(values));
            fieldTypes = fieldTypes == null ? null : Map.copyOf(fieldTypes);
        }
        /** 读取白名单字段。 */
        public Object value(String name) { return values.get(name); }
    }

    /**
     * 条件 AST。
     * @author owlzhangfq@gmail.com
     */
    public sealed interface ConditionAst permits Comparison, Logical, Negation, Membership {
        /** 在受限上下文中求值。 */
        boolean evaluate(EvaluationContext context);
    }
    /**
     * 比较表达式。
     * @author owlzhangfq@gmail.com
     */
    public record Comparison(String field, Operator operator, String literal) implements ConditionAst {
        public Comparison { if (field == null || !field.matches("[a-zA-Z][a-zA-Z0-9_.]{0,63}")) throw new DomainException(ErrorCode.INVALID_CONDITION, "Field is not allowed"); }
        public boolean evaluate(EvaluationContext c) {
            Object raw = c.value(field);
            String declaredType = c.fieldTypes() == null ? null : c.fieldTypes().get(field);
            if (c.fieldTypes() != null && declaredType == null) throw new DomainException(ErrorCode.INVALID_CONDITION, "Condition field is not declared");
            boolean absent = c.fieldTypes() == null ? raw == null : FormSchema.empty(raw, FormSchema.FieldType.valueOf(declaredType));
            if (absent) return operator == Operator.NOT_EXISTS;
            if (operator == Operator.EXISTS) return true;
            if (operator == Operator.NOT_EXISTS) return false;
            int cmp;
            if (c.fieldTypes() != null) {
                cmp = switch (FormSchema.FieldType.valueOf(declaredType)) {
                    case NUMBER -> FormSchema.decimal(raw.toString()).compareTo(FormSchema.decimal(literal));
                    case BOOLEAN -> Boolean.compare((Boolean) raw, Boolean.parseBoolean(literal));
                    case DATE, TEXT, TEXTAREA, SELECT -> raw.toString().compareTo(literal);
                    case TABLE, ATTACHMENT, MULTI_SELECT, PERSON, DEPARTMENT -> throw new DomainException(ErrorCode.INVALID_CONDITION, "Structured fields only support presence conditions");
                };
            } else {
                try { cmp = new BigDecimal(raw.toString()).compareTo(new BigDecimal(literal)); }
                catch (NumberFormatException ex) { cmp = raw.toString().compareTo(literal); }
            }
            return switch (operator) { case EQ -> cmp == 0; case NE -> cmp != 0; case GT -> cmp > 0; case GE -> cmp >= 0; case LT -> cmp < 0; case LE -> cmp <= 0; default -> false; };
        }
    }
    /**
     * 逻辑表达式。
     * @author owlzhangfq@gmail.com
     */
    public record Logical(Kind kind, List<ConditionAst> terms) implements ConditionAst {
        public Logical { terms = List.copyOf(terms == null ? List.of() : terms); }
        public boolean evaluate(EvaluationContext c) { return kind == Kind.AND ? terms.stream().allMatch(x -> x.evaluate(c)) : terms.stream().anyMatch(x -> x.evaluate(c)); }
    }
    /**
     * 对完整条件结果取反；未填写的比较原本为 false，取反后为 true。
     * @author owlzhangfq@gmail.com
     */
    public record Negation(ConditionAst term) implements ConditionAst {
        /** 使用与比较表达式一致的缺失值语义。 */
        public boolean evaluate(EvaluationContext context) { return !term.evaluate(context); }
    }
    /**
     * 枚举集合判断；单选要求取值在集合内，多选只要有一项在集合内即成立。
     * @author owlzhangfq@gmail.com
     */
    public record Membership(String field, List<String> literals) implements ConditionAst {
        public Membership { literals = List.copyOf(literals); }
        /** 未填写不属于任何集合；值按枚举原文精确匹配。 */
        public boolean evaluate(EvaluationContext context) {
            String type = context.fieldTypes() == null ? null : context.fieldTypes().get(field);
            if (!"SELECT".equals(type) && !"MULTI_SELECT".equals(type)) {
                throw new DomainException(ErrorCode.INVALID_CONDITION, "Membership requires a declared select field");
            }
            Object value = context.value(field);
            if ("MULTI_SELECT".equals(type)) return value instanceof List<?> selected && selected.stream().anyMatch(literals::contains);
            return !FormSchema.empty(value, FormSchema.FieldType.SELECT) && literals.contains(value.toString());
        }
    }
    /**
     * 比较运算符。
     * @author owlzhangfq@gmail.com
     */
    public enum Operator { EQ, NE, GT, GE, LT, LE, EXISTS, NOT_EXISTS }
    /**
     * 逻辑运算符。
     * @author owlzhangfq@gmail.com
     */
    public enum Kind { AND, OR }
}
