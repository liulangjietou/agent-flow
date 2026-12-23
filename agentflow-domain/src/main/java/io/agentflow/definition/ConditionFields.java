package io.agentflow.definition;

import java.util.LinkedHashSet;
import java.util.Set;
import static io.agentflow.definition.DefinitionModels.*;

/**
 * 从受限条件中取出引用的字段，不求值。
 * @author owlzhangfq@gmail.com
 */
public final class ConditionFields {
    private ConditionFields() { }

    /** 条件引用的全部字段，按出现顺序去重。 */
    public static Set<String> of(ConditionAst condition) {
        var fields = new LinkedHashSet<String>();
        collect(condition, false, fields);
        return fields;
    }

    /** 明确判断过“是否已填写”的字段。 */
    static Set<String> presenceChecked(ConditionAst condition) {
        var fields = new LinkedHashSet<String>();
        collect(condition, true, fields);
        return fields;
    }

    private static void collect(ConditionAst condition, boolean presenceOnly, Set<String> fields) {
        if (condition instanceof Comparison comparison) {
            if (!presenceOnly || comparison.operator() == Operator.EXISTS || comparison.operator() == Operator.NOT_EXISTS) fields.add(comparison.field());
        } else if (condition instanceof Membership membership) {
            if (!presenceOnly) fields.add(membership.field());
        } else if (condition instanceof Negation negation) collect(negation.term(), presenceOnly, fields);
        else if (condition instanceof Logical logical) logical.terms().forEach(term -> collect(term, presenceOnly, fields));
    }
}
