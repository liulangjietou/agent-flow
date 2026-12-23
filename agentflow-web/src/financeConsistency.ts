/** 等待授权和处理中属于正常过程。@author owlzhangfq@gmail.com */
export type ConsistencyKind = 'MISMATCH' | 'UNKNOWN_RESULT' | 'ACTION_REQUIRED' | 'PROCESSING' | 'WAITING_AUTHORIZATION'
/** 只含核对所需的编号、轮次和状态，不含金额与账户。@author owlzhangfq@gmail.com */
export interface ConsistencyItem {
  key: string; kind: ConsistencyKind; reason: string; source: 'PROCUREMENT_PAYMENT' | 'EXPENSE'; businessId: string; applicationId: string; businessNo: string; title: string
  applicationStatus: string; roundNo: number | null; reservedRoundNo: number | null; stage: 'HOLD' | 'PAYMENT' | 'SETTLEMENT' | null; operationId: string | null; operationStatus: string | null
  since: string | null; attentionAt: string | null; overdue: boolean
}
/** incomplete 表示有单据读取失败而没有列出。@author owlzhangfq@gmail.com */
export interface ConsistencyResult { observedAt: string; from: string; to: string; attentionAfterSeconds: number; incomplete: boolean; items: ConsistencyItem[] }

export const consistencyKinds: Record<ConsistencyKind, string> = { MISMATCH: '确认不一致', UNKNOWN_RESULT: '结果未知', ACTION_REQUIRED: '待人工处理', PROCESSING: '处理中', WAITING_AUTHORIZATION: '等待授权' }
export const consistencySources = { PROCUREMENT_PAYMENT: '采购付款', EXPENSE: '费用报销' } as const
const STAGES = { HOLD: '原应付预留', PAYMENT: '银行付款', SETTLEMENT: 'ERP 核销' } as const
const STATUSES: Record<string, string> = { DRAFT: '草稿', IN_APPROVAL: '审批中', RETURNED: '已退回', WITHDRAWN: '已撤回', REJECTED: '已驳回', APPROVED: '已批准', REVOKED: '已撤销', CANCELLED: '已作废' }
const OPERATIONS: Record<string, string> = { QUEUED: '排队中', RESERVING: '预留中', CHECKING: '检查中', SENDING: '发送中', SETTLING: '核销中', QUERYING: '查询中', UNKNOWN: '结果未知', NOT_FOUND: '查无记录', HELD: '已预留',
  SUCCEEDED: '付款成功', SETTLED: '已核销', REJECTED: '已拒绝', FAILED: '明确失败', EXPIRED: '已过期', VOIDED: '已停止', REVERSED: '已冲回', RECONCILING: '结果有矛盾' }

/** 预期与实际分开写，处理建议只指向原单据的现有入口。 */
export function consistencyText(item: ConsistencyItem): { expected: string; observed: string; advice: string } {
  const status = STATUSES[item.applicationStatus] ?? item.applicationStatus, stage = item.stage ? STAGES[item.stage] ?? item.stage : '付款'
  const operation = item.operationStatus ? `${stage}：${OPERATIONS[item.operationStatus] ?? item.operationStatus}` : ''
  const verify = '打开原单据核对，不要另外新建付款。'
  switch (item.reason) {
    case 'RESERVATION_NOT_RELEASED': return { expected: `单据${status}后，应付占用随即释放`, observed: `第 ${item.reservedRoundNo} 轮的应付占用仍未释放`, advice: '请管理员核对审批与占用记录。系统不会自动释放。' }
    case 'RESERVATION_ROUND_MISMATCH': return { expected: `应付占用属于当前第 ${item.roundNo} 轮`, observed: `占用仍属于第 ${item.reservedRoundNo} 轮`, advice: '请管理员核对重提记录。处理前不要授权付款。' }
    case 'RESERVATION_BINDING_MISMATCH': return { expected: '占用与申请、轮次和应付单据一致', observed: '占用记录与原提交内容对不上，或无法读取', advice: '请管理员核对原始数据。处理前不要授权付款。' }
    case 'RESERVATION_MISSING': return { expected: `“${status}”状态下保留第 ${item.roundNo} 轮的应付占用`, observed: '没有找到有效占用', advice: '请管理员核对原因。处理前不要授权付款。' }
    case 'AUTHORIZED_AFTER_STOP': return { expected: `单据${status}后不应有生效的付款授权`, observed: '仍有生效的付款授权', advice: '立即打开原单据，核对付款是否已经发出。' }
    case 'EXTERNAL_CONFLICT': return { expected: '外部系统多次返回的结果一致', observed: operation, advice: '打开原单据的争议处理，按银行或 ERP 凭据核对。' }
    case 'RESULT_UNKNOWN': return { expected: '外部系统返回明确结果', observed: operation, advice: '打开原单据，用原编号查询结果，不要另外新建付款。' }
    case 'RESULT_NOT_FOUND': return { expected: '外部系统能查到原操作', observed: operation, advice: verify }
    case 'ATTEMPT_ENDED': return { expected: '付款流程继续完成', observed: operation, advice: '打开原单据查看原因，再决定是否重新授权。' }
    case 'PAYMENT_REVERSED': return { expected: '付款成功并完成核销', observed: operation, advice: '打开原单据，核对回款登记和账务调整。' }
    case 'EXTERNAL_PROCESSING': return { expected: '外部系统处理完成', observed: operation, advice: '等待处理。超过提醒时限后，打开原单据查询。' }
    case 'AWAITING_CASHIER': return { expected: '出纳办理付款', observed: operation || '已授权，尚未办理', advice: '等待出纳办理。' }
    case 'AWAITING_SETTLEMENT': return { expected: '财务完成 ERP 核销', observed: operation, advice: '打开原单据办理核销。' }
    case 'AWAITING_LOCAL_COMPLETION': return { expected: '本地占用随核销结束', observed: operation, advice: '等待系统完成。超过提醒时限后请管理员核对。' }
    case 'AUTHORIZATION_PENDING': return { expected: '财务决定是否授权付款', observed: '单据已批准，尚未授权', advice: '尚未授权不是故障，按付款计划办理。' }
    default: return { expected: '状态一致', observed: operation || `单据${status}`, advice: `未识别的结论 ${item.reason}，请升级页面后重试。` }
  }
}

/** 缺少字段或结论无法识别时按读取失败处理，不能显示成“没有异常”。 */
export function readConsistency(value: unknown): ConsistencyResult {
  const result = value as ConsistencyResult | null
  if (!result || !Array.isArray(result.items) || typeof result.observedAt !== 'string' || typeof result.incomplete !== 'boolean' || !Number.isFinite(result.attentionAfterSeconds)
      || result.items.some(item => !item || typeof item.key !== 'string' || typeof item.applicationId !== 'string' || typeof item.reason !== 'string' || !consistencyKinds[item.kind] || !consistencySources[item.source])) {
    throw new Error('检查结果格式不正确，请升级服务或稍后重试。')
  }
  return result
}

/**
 * 日期或账号改变后旧请求失效，失败时不保留上一次的结论。
 * @author owlzhangfq@gmail.com
 */
export class FinanceConsistencyQuery {
  result: ConsistencyResult | null = null
  loading = false
  error = ''
  private generation = 0
  private controller: AbortController | null = null
  constructor(private fetchResult: (filter: { from: string; to: string }, signal: AbortSignal) => Promise<unknown>) {}

  /** 清空结果并使迟到的响应失效。 */
  clear() { this.generation++; this.controller?.abort(); this.controller = null; this.result = null; this.loading = false; this.error = '' }

  /** 每次都重新读取，不在本地推断处理结果。 */
  async load(scope: string, filter: { from: string; to: string }) {
    this.clear()
    if (!scope) return
    const generation = this.generation, controller = new AbortController()
    this.controller = controller; this.loading = true
    let timedOut = false
    const timer = setTimeout(() => { timedOut = true; controller.abort() }, 30_000)
    try {
      const result = readConsistency(await this.fetchResult({ from: filter.from, to: filter.to }, controller.signal))
      if (generation === this.generation) this.result = result
    } catch (cause) {
      if (generation !== this.generation) return
      const failure = cause as { code?: string; message?: string }
      this.error = timedOut ? '检查超时，请缩小日期范围后重试。' : failure.code === 'FINANCE_CONSISTENCY_RANGE_TOO_LARGE' ? '这段日期内未完成的单据过多，请缩小范围后重试。' : failure.message ?? '检查失败，请重试。'
    } finally {
      clearTimeout(timer)
      if (generation === this.generation) { this.loading = false; this.controller = null }
    }
  }
}
