/** 当前任务可退回的节点和可追加的审批人。@author owlzhangfq@gmail.com */
export interface TaskRoutingOptions { taskId: string; applicationVersion: number; returnTargets: { nodeId: string; nodeName: string }[]; additionalApprovers: string[] }
export interface TaskReturnInput { targetNodeId: string; comment: string; expectedVersion: number }
export interface TaskAppendInput { targetUser: string; comment?: string; expectedVersion: number }
export interface TaskRoutingReceipt { taskId: string; applicationId: string; applicationVersion: number; action: 'RETURN_TO_NODE' | 'APPEND_APPROVER'; targetNodeId?: string | null; targetUser?: string | null; auditEventId: string }
/** 页面提交的命令，由工作台统一执行并刷新。@author owlzhangfq@gmail.com */
export type TaskRoutingCommand = { kind: 'return'; input: TaskReturnInput; label: string } | { kind: 'append'; input: TaskAppendInput; label: string }

const text = (value: unknown): value is string => typeof value === 'string' && value.length > 0
const unreadable = () => ({ status: 0, code: 'RESPONSE_UNREADABLE', message: '服务器返回的办理选项或回执无法核对，请刷新后重试。' })

/** 选项必须属于当前任务，缺项或重复时不展示。 */
export function readTaskRouting(value: unknown, taskId: string): TaskRoutingOptions {
  const options = value as TaskRoutingOptions | null
  if (!options || options.taskId !== taskId || !Number.isSafeInteger(options.applicationVersion)
    || !Array.isArray(options.returnTargets) || !options.returnTargets.every(node => node && text(node.nodeId) && text(node.nodeName))
    || !Array.isArray(options.additionalApprovers) || !options.additionalApprovers.every(text)
    || new Set(options.returnTargets.map(node => node.nodeId)).size !== options.returnTargets.length
    || new Set(options.additionalApprovers).size !== options.additionalApprovers.length) throw unreadable()
  return options
}
/** 版本必须在原命令上增加一次，否则保留原请求供恢复。 */
export function validateTaskRoutingReceipt(value: unknown, taskId: string, action: TaskRoutingReceipt['action'], input: TaskReturnInput | TaskAppendInput) {
  const receipt = value as TaskRoutingReceipt | null
  if (!receipt || receipt.taskId !== taskId || receipt.action !== action || receipt.applicationVersion !== input.expectedVersion + 1
    || !text(receipt.auditEventId) || ('targetNodeId' in input ? receipt.targetNodeId !== input.targetNodeId : receipt.targetUser !== input.targetUser)) throw unreadable()
}
