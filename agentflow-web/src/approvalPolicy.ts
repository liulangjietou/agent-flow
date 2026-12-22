/** 设计器与办理页共用审批方式名称；未知配置保留原值。@author owlzhangfq@gmail.com */
export const approvalModes = ['SINGLE', 'ALL', 'ANY', 'PERCENT'] as const

/** 比例只作展示，不在浏览器重新计算已冻结的实际门槛。 */
export function approvalPolicyLabel(mode = 'SINGLE', percentage?: string | number | null, rejection?: string): string {
  if (rejection === 'VOTE') return approvalPolicyLabel(mode, percentage) + '（驳回计票）'
  if (mode === 'SINGLE') return '单人审批'
  if (mode === 'ALL') return '全员会签'
  if (mode === 'ANY') return '任一人通过'
  if (mode === 'PERCENT') return percentage === undefined || percentage === null || percentage === '' ? '按比例会签' : `${percentage}% 会签`
  return `未知方式：${mode}`
}

/** 有实际独立任务的方式才展示会签语义，单人候选池不误称会签。 */
export function isCountersignMode(mode?: string): boolean {
  return mode === 'ALL' || mode === 'ANY' || mode === 'PERCENT'
}

/** 只有门槛低于全员的方式才可以把驳回计为反对票。 */
export function countsRejections(mode?: string): boolean { return mode === 'ANY' || mode === 'PERCENT' }
