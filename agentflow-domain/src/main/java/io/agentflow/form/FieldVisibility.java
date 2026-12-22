package io.agentflow.form;

/**
 * 审批节点对字段的权限；可编辑只授权当前节点直接办理人填写，脱敏不返回任何原值，隐藏不返回字段及其内容。
 * @author owlzhangfq@gmail.com
 */
public enum FieldVisibility {
    EDITABLE, READ_ONLY, MASKED, HIDDEN;

    /** 并行节点权限冲突时保留较严格的配置。 */
    public static FieldVisibility stricter(FieldVisibility left, FieldVisibility right) {
        return left.ordinal() >= right.ordinal() ? left : right;
    }

    /** 可编辑同样可以完整读取，只有脱敏和隐藏限制内容。 */
    public boolean restrictsReading() { return this == MASKED || this == HIDDEN; }
}
