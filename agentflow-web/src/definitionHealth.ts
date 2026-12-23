import type { ValidationResult } from './api'
import { simulationIssue } from './definitionSimulation.js'

/** 与服务端体检分级一致：阻断发布、可确定的风险、依赖提交数据的待验证项。@author owlzhangfq@gmail.com */
export type HealthLevel = 'BLOCKING' | 'WARNING' | 'UNVERIFIED'
/** 一条可定位的体检结果；relatedIds 可能是节点、连线或字段。@author owlzhangfq@gmail.com */
export interface HealthFinding {
  level: HealthLevel; rule: string; targetId?: string | null; fieldKey?: string | null; relatedIds: string[]
  sampleValue?: string | null; missingValue: boolean; detail?: string | null
}
/** 阈值及其两侧的实际走向；没有 edgeId 表示没有分支可走。@author owlzhangfq@gmail.com */
export interface BranchSample { gatewayId: string; field: string; value?: string | null; missingValue: boolean; edgeId?: string | null }

export const healthLevels: Record<HealthLevel, string> = { BLOCKING: '阻断发布', WARNING: '警告', UNVERIFIED: '待验证' }

const RULES: Record<string, { reason: string; advice: string }> = {
  BRANCH_COVERAGE_GAP: { reason: '有输入无法进入任何分支。', advice: '补齐条件，或设置“其他情况”分支。' },
  BRANCH_OVERLAP: { reason: '多个分支同时满足，执行时按分支顺序取第一个。', advice: '让各分支条件互不重叠，或确认当前顺序符合业务规则。' },
  BRANCH_COVERAGE_UNPROVEN: { reason: '条件涉及多个字段或非数字字段，无法自动证明覆盖所有输入。', advice: '设置“其他情况”分支，并用模拟运行核对每种业务场景。' },
  BRANCH_SAMPLE_REQUIRED: { reason: '无法自动列出每种取值的走向。', advice: '在“模拟运行”中为相关字段补充样本，至少包含边界值、普通值和未填写。' },
  ASSIGNEE_DECIDED_AT_RUNTIME: { reason: '审批人要到提交时才能确定，现在不能判断是否有人可办。', advice: '核对来源字段或任职关系的数据是否完整，并用真实任职提交一份测试申请。' },
  APPROVER_ALWAYS_EXCLUDED: { reason: '候选人必然已办理前序审批，按职责分离规则会全部被排除，前序审批将无法通过。', advice: '为此节点增加其他候选人，或调整“不同审批人”的引用。' },
  APPROVER_MAY_BE_EXCLUDED: { reason: '候选人较少，恰好是发起人或已办理前序审批时，会没有人可以办理。', advice: '增加候选人，保证排除一人后仍有人可以办理。' },
  APPROVER_EXCLUSION_UNKNOWN: { reason: '前序审批人要到提交时才能确定，可能与此节点的候选人重合。', advice: '增加候选人，或核对两个节点的实际人员不会重合。' },
  EDIT_AFFECTS_LOCKED_FIELD: { reason: '此节点可以修改该字段，但受它控制的字段不能在此节点填写。修改后若相关字段需要补填或清空，保存会被拒绝。', advice: '同时授权填写相关字段，或取消此节点对该字段的编辑权限。' },
  EDIT_DEPENDS_ON_HIDDEN_FIELD: { reason: '此节点可以填写该字段，但决定它是否显示的字段对此节点隐藏或脱敏。', advice: '向此节点开放相关字段的只读权限，或取消该字段的编辑权限。' },
  CONDITION_FIELD_MAY_BE_MISSING: { reason: '该字段可以不填，或在某些情况下不显示。未填写时条件不成立，会进入“其他情况”分支。', advice: '将字段设为必填，或在条件中明确判断是否已填写。' },
  CONDITION_FIELD_EDITED_AFTER_BRANCH: { reason: '分支选定之后，后续节点仍能修改判断依据，已选的路径不会重新计算。', advice: '把修改放在分支之前，或取消后续节点对相关字段的编辑权限。' }
}

/** 阻断项沿用已有错误说明；未收录的规则保留编号供核对。 */
export function healthText(finding: HealthFinding) {
  const text = RULES[finding.rule]
  if (text) return text
  const error = [finding.rule, finding.fieldKey, finding.targetId, finding.detail].filter(Boolean).join(':')
  return { reason: simulationIssue(finding.rule === 'INVALID_CONDITION_AT' || !finding.fieldKey ? error : finding.rule).label, advice: '定位后按说明修改，页面会自动重新检查。' }
}

/** 升级过程中旧服务只返回错误和分支诊断，仍须完整展示阻断原因。 */
export function healthFindings(result: ValidationResult | null): HealthFinding[] {
  if (!result) return []
  if (result.findings) return result.findings
  return [...result.errors.filter(error => !error.startsWith('BRANCH_COVERAGE_GAP:')).map(error => {
    const { target } = simulationIssue(error), rule = error.split(':', 1)[0]!
    return { level: 'BLOCKING' as const, rule, targetId: target || null, relatedIds: [], missingValue: false, detail: target ? null : error.slice(rule.length + 1) || null }
  }), ...result.branchDiagnostics.map(item => ({ level: item.severity === 'ERROR' ? 'BLOCKING' as const : 'WARNING' as const, rule: item.code, targetId: item.gatewayId, fieldKey: item.field || null,
    relatedIds: item.edgeIds, sampleValue: item.sampleValue, missingValue: item.missingValue }))]
}
