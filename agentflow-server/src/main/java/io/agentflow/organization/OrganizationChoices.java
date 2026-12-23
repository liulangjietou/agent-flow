package io.agentflow.organization;

import io.agentflow.form.FormSchema;
import io.agentflow.form.FormSchema.FieldType;
import io.agentflow.form.FormValidationException;
import io.agentflow.mybatis.SqlRow;
import io.agentflow.mybatis.SqlRows;
import io.agentflow.organization.mapper.OrganizationChoicesMapper;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 表单中人员和部门字段的可选对象、名称回显和提交核对，只暴露同租户的名称，不返回登录账号。
 * @author owlzhangfq@gmail.com
 */
@Service
public class OrganizationChoices {
    static final int SEARCH_LIMIT = 20;

    private final OrganizationChoicesMapper mapper;

    /** 直接读取本地目录，不缓存人员启停状态。 */
    public OrganizationChoices(OrganizationChoicesMapper mapper) { this.mapper = mapper; }

    /** 只列出在用对象，最多二十条，其余通过名称继续缩小范围。 */
    public List<Choice> search(String tenantId, Kind kind, String name) {
        // 输入按字面量匹配，百分号和下划线不作通配符。
        String pattern = "%" + name.strip().toLowerCase(Locale.ROOT).replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        return SqlRows.map(kind == Kind.PERSON ? mapper.people(tenantId, pattern, SEARCH_LIMIT)
                : mapper.departments(tenantId, pattern, SEARCH_LIMIT), row -> choice(kind, row));
    }

    /** 回显已保存对象的当前名称，已停用的也返回，不存在的不返回。 */
    public List<Choice> resolve(String tenantId, Kind kind, List<UUID> ids) {
        if (ids.isEmpty()) return List.of();
        var keys = ids.stream().distinct().map(UUID::toString).toList();
        return SqlRows.map(kind == Kind.PERSON ? mapper.peopleByIds(tenantId, keys) : mapper.departmentsByIds(tenantId, keys),
                row -> choice(kind, row));
    }

    /** 提交时所选人员和部门必须属于本租户且仍在使用；草稿保存不检查，避免停用后无法修改其他内容。 */
    public void requireActive(String tenantId, FormSchema schema, Map<String, Object> payload) {
        if (schema == null) return;
        var references = new ArrayList<Reference>();
        for (var field : schema.fields()) {
            Object value = payload.get(field.key());
            collect(references, field, value, field.key());
            if (field.type() != FieldType.TABLE || !(value instanceof List<?> rows)) continue;
            for (int index = 0; index < rows.size(); index++) {
                if (!(rows.get(index) instanceof Map<?, ?> row)) continue;
                for (var column : field.columns()) collect(references, column, row.get(column.key()), field.key() + "[" + index + "]." + column.key());
            }
        }
        var errors = new LinkedHashMap<String, String>();
        for (var kind : Kind.values()) {
            var selected = references.stream().filter(reference -> reference.kind() == kind).toList();
            var active = resolve(tenantId, kind, selected.stream().map(Reference::id).toList()).stream().filter(Choice::active).map(Choice::id).toList();
            selected.stream().filter(reference -> !active.contains(reference.id())).forEach(reference -> errors.put(reference.path(), "REFERENCE_UNAVAILABLE"));
        }
        if (!errors.isEmpty()) throw new FormValidationException(errors);
    }

    /** 标识格式由表单契约校验，这里只收集格式正确的引用。 */
    private static void collect(List<Reference> references, FormSchema.Field field, Object value, String path) {
        if (!field.type().organization() || !(value instanceof String text) || text.isEmpty()) return;
        try { references.add(new Reference(Kind.valueOf(field.type().name()), UUID.fromString(text), path)); }
        catch (IllegalArgumentException invalid) { /* 由随后的表单校验返回 INVALID_REFERENCE。 */ }
    }

    private static Choice choice(Kind kind, SqlRow row) {
        return new Choice(UUID.fromString(row.getString("id")), kind, row.getString("label"), row.getString("detail"), row.getBoolean("active"));
    }

    /**
     * 与表单字段类型同名。
     * @author owlzhangfq@gmail.com
     */
    public enum Kind { PERSON, DEPARTMENT }

    /**
     * detail 用于区分重名：人员为其任一在职部门，部门为所属法人。
     * @author owlzhangfq@gmail.com
     */
    public record Choice(UUID id, Kind kind, String label, String detail, boolean active) { }

    /** @author owlzhangfq@gmail.com */
    private record Reference(Kind kind, UUID id, String path) { }
}
