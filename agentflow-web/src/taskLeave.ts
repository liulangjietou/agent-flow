import type { UnsavedConfirmation } from './unsavedConfirmation'

/** 离开判断需要的待办状态；全部即时读取，等待答复期间的变化也会生效。 */
export interface TaskLeaveContext {
  confirmation: Pick<UnsavedConfirmation, 'active' | 'choose'>
  scope: () => string
  taskId: () => string | undefined
  dirty: () => boolean
  busy: () => boolean
  savable: () => boolean
  alive: () => boolean
  /** 返回是否已确认保存成功；校验不通过、请求失败和结果未知都返回 false。 */
  save: () => Promise<boolean>
  beforeAsk: () => void
  onBusy: () => void
  onSaveFailed: () => void
}
export type LeaveTask = (confirmLabel: string, operation: () => unknown) => Promise<boolean>

/**
 * 离开正在填写的待办前先由用户选择保存、放弃或继续编辑，只有前两项成立才执行原动作。
 * @author owlzhangfq@gmail.com
 */
export function createTaskLeave(context: TaskLeaveContext): LeaveTask {
  return async (confirmLabel, operation) => {
    if (!context.dirty()) { await operation(); return true }
    if (context.confirmation.active) return false
    if (context.busy()) { context.onBusy(); return false }
    const scope = context.scope(), taskId = context.taskId(), savable = context.savable()
    const sameTask = () => context.alive() && context.scope() === scope && context.taskId() === taskId
    context.beforeAsk()
    const choice = await context.confirmation.choose(confirmLabel, sameTask, {
      title: '本节点填写的内容尚未保存',
      description: savable
        ? '可以先保存再继续，也可以放弃本次填写。放弃只影响当前待办，已保存的内容不变。选择“继续编辑”返回原处。'
        : '当前不能保存。放弃只影响当前待办，已保存的内容不变。选择“继续编辑”返回原处，待可以保存时再处理。',
      ...(savable ? { saveLabel: '保存并继续' } : {})
    })
    if (choice === 'cancel') return false
    if (choice === 'save' && !await context.save()) {
      if (sameTask()) context.onSaveFailed()
      return false
    }
    // 保存成功后原待办已关闭，只需确认仍是同一账号。
    if (!context.alive() || context.scope() !== scope) return false
    await operation()
    return true
  }
}
