/** 管理员可见的本轮未完成待办，只含责任信息。@author owlzhangfq@gmail.com */
export interface ReassignableTask {
  taskId: string; nodeId: string; nodeName?: string | null; assignee?: string | null; effectiveApprovers: string[]
  countersign: boolean; reassignable: boolean; createdAt: string; dueAt?: string | null
}
/** @author owlzhangfq@gmail.com */
export interface TaskReassignmentInput { targetUser: string; reason: string; expectedVersion: number }
/** @author owlzhangfq@gmail.com */
export interface TaskReassignmentReceipt {
  taskId: string; applicationId: string; roundNo: number; applicationVersion: number
  previousAssignee?: string | null; assignee: string; auditEventId: string
}
const text = (value: unknown): value is string => typeof value === 'string' && !!value.trim()
const optionalText = (value: unknown) => value == null || text(value)
const optionalTime = (value: unknown) => value == null || text(value) && Number.isFinite(Date.parse(value))
const distinct = (value: unknown): value is string[] => Array.isArray(value) && value.every(text) && new Set(value).size === value.length

/** 待办清单异常时不提供改派入口，避免按错误责任人操作。 */
export function readReassignableTasks(value: unknown): ReassignableTask[] {
  const items = value as ReassignableTask[]
  if (!Array.isArray(items) || new Set(items.map(item => item?.taskId)).size !== items.length || items.some(item => !item || !text(item.taskId)
      || !text(item.nodeId) || !optionalText(item.assignee) || !distinct(item.effectiveApprovers)
      || typeof item.countersign !== 'boolean' || typeof item.reassignable !== 'boolean'
      || !text(item.createdAt) || !optionalTime(item.createdAt) || !optionalTime(item.dueAt))) {
    throw new Error('待办责任信息无法核对，请重新读取。')
  }
  return items
}

/** 可选人员以服务端规则为准，页面不自行推断资格。 */
export function readReassignmentTargets(value: unknown): string[] {
  if (!distinct(value)) throw new Error('可改派人员无法核对，请重新读取。')
  return value
}

/** 版本来自当前申请详情，目标必须在已读取的可选人员中。 */
export function reassignmentInput(targets: string[], target: string, reason: string, version: number): TaskReassignmentInput {
  const comment = reason.trim()
  if (!targets.includes(target)) throw new Error('请选择可以接手的审批人。')
  if (!comment || comment.length > 2000) throw new Error('请填写 1 至 2000 字的改派原因。')
  if (!Number.isSafeInteger(version) || version < 1) throw new Error('申请版本无效，请刷新申请详情。')
  return { targetUser: target, reason: comment, expectedVersion: version }
}

/** 在原请求恢复槽清除前校验回执；成功响应损坏时仍保留原幂等键。 */
export function validateReassignmentReceipt(value: unknown, applicationId: string, roundNo: number, taskId: string, input: TaskReassignmentInput) {
  const receipt = value as TaskReassignmentReceipt
  if (!receipt || receipt.taskId !== taskId || receipt.applicationId !== applicationId || receipt.roundNo !== roundNo
      || receipt.applicationVersion !== input.expectedVersion + 1 || receipt.assignee !== input.targetUser
      || !optionalText(receipt.previousAssignee) || !text(receipt.auditEventId)) {
    throw { status: 0, code: 'RESPONSE_UNREADABLE', message: '改派回执未能核实，请恢复上次操作确认结果。' }
  }
  return receipt
}
