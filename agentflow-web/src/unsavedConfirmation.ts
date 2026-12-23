export interface ConfirmationRequest { id: number; confirmLabel: string; title?: string; description?: string; saveLabel?: string }
/** 继续编辑为 false，放弃为 true；只有提供保存按钮的请求才会答复 save。 */
export type ConfirmationAnswer = boolean | 'save'
export type LeaveChoice = 'cancel' | 'discard' | 'save'
type ConfirmationContent = Pick<ConfirmationRequest, 'title' | 'description' | 'saveLabel'>

/**
 * 只保管一项待确认意图；取消、会话失效与卸载均不能放行后续操作。
 * @author owlzhangfq@gmail.com
 */
export class UnsavedConfirmation {
  active: ConfirmationRequest | null = null
  private pending: { id: number; resolve: (answer: ConfirmationAnswer) => void } | null = null
  private sequence = 0
  private disposed = false

  /** 重复点击直接拒绝，不替换原对话框，也不共享确认结果。 */
  async confirm(confirmLabel: string, allowed: () => boolean, required = true,
    content: Pick<ConfirmationRequest, 'title' | 'description'> = {}): Promise<boolean> {
    if (this.disposed || this.pending || !allowed()) return false
    const accepted = required ? await this.ask(confirmLabel, content) === true : true
    return accepted && !this.disposed && allowed()
  }

  /** 需要区分保存与放弃的离开动作；条件失效时一律按继续编辑处理。 */
  async choose(confirmLabel: string, allowed: () => boolean, content: ConfirmationContent): Promise<LeaveChoice> {
    if (this.disposed || this.pending || !allowed()) return 'cancel'
    const answer = await this.ask(confirmLabel, content)
    if (!answer || this.disposed || !allowed()) return 'cancel'
    return answer === 'save' ? 'save' : 'discard'
  }

  private ask(confirmLabel: string, content: ConfirmationContent) {
    return new Promise<ConfirmationAnswer>(resolve => {
      const id = ++this.sequence
      this.pending = { id, resolve }
      this.active = { id, confirmLabel, ...content }
    })
  }

  /** 答复绑定当前请求，忽略旧组件卸载或重复点击留下的延迟事件。 */
  answer(id: number, answer: ConfirmationAnswer) {
    if (this.pending?.id !== id) return
    const resolve = this.pending.resolve
    this.pending = null
    this.active = null
    resolve(answer)
  }

  /** 会话变化时关闭对话框并取消原意图。 */
  cancel() {
    if (this.pending) this.answer(this.pending.id, false)
  }

  /** 页面卸载后连已答复但尚未恢复执行的 Promise 也必须失效。 */
  dispose() {
    this.disposed = true
    this.cancel()
  }
}
