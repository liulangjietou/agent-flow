/** 企业会话的实际身份和到期时间。@author owlzhangfq@gmail.com */
export interface EnterpriseSession { actor: { tenantId: string; userId: string; roles: string[] }; expiresAt: string }

/** 服务端只在剩余两分钟内换取新令牌，页面留出余量在窗口内请求。 */
const REFRESH_AHEAD_MS = 90_000
const MIN_DELAY_MS = 15_000
const RETRY_DELAY_MS = 30_000
/** 浏览器计时器超过 32 位毫秒会立即触发，过长的会话分段等待。 */
const MAX_DELAY_MS = 6 * 60 * 60 * 1000
const LOCK_NAME = 'agentflow.session-refresh'

interface Ports {
  refresh: () => Promise<EnterpriseSession>
  /** 角色可能在续期时变化，页面据此更新入口；账号不同则不接受。 */
  accept: (session: EnterpriseSession) => void
  now?: () => number
  schedule?: (work: () => void, delay: number) => unknown
  cancel?: (timer: unknown) => void
  locks?: { request: (name: string, work: () => Promise<void>) => Promise<unknown> }
}

/**
 * 到期前自动续期。续期失败不改变页面状态：无法续期时停止，由原有的会话恢复流程处理到期；
 * 身份源或网络暂不可用时稍后再试。
 */
export function createSessionKeeper(ports: Ports) {
  const now = ports.now ?? Date.now
  const schedule = ports.schedule ?? ((work, delay) => setTimeout(work, delay))
  const cancel = ports.cancel ?? (timer => clearTimeout(timer as ReturnType<typeof setTimeout>))
  let timer: unknown, generation = 0

  function next(delay: number, current: number) { timer = schedule(() => { void run(current) }, Math.min(MAX_DELAY_MS, Math.max(MIN_DELAY_MS, delay))) }

  async function run(current: number) {
    const work = async () => {
      if (current !== generation) return
      try {
        const session = await ports.refresh()
        if (current !== generation) return
        ports.accept(session)
        next(Date.parse(session.expiresAt) - now() - REFRESH_AHEAD_MS, current)
      } catch (error) {
        const status = (error as { status?: number }).status ?? 0
        if (current === generation && (status === 0 || status >= 500)) next(RETRY_DELAY_MS, current)
      }
    }
    // 多个标签共用一份服务端会话，逐个请求可避免同一刷新令牌被并发使用。
    const locks = ports.locks ?? (globalThis.navigator?.locks as Ports['locks'])
    await (locks ? locks.request(LOCK_NAME, work) : work())
  }

  function stop() { generation++; cancel(timer); timer = undefined }
  return { start() { stop(); void run(generation) }, stop }
}
