import { usageKinds, usageOutcomes } from './expenseHandling.js'

export type AgentPurpose = keyof typeof usageKinds
/** 空值表示没有样本，不能当作零。@author owlzhangfq@gmail.com */
export interface AgentStatistics {
  runs: number; succeeded: number; failed: number; unfinished: number; successRatePercent: number | null; failures: Record<string, number>
  executionP95Millis: number | null; executionSamples: number; queueP95Millis: number | null; queueSamples: number
  reportedRuns: number; notReportedRuns: number; invalidUsageRuns: number; inputTokens: number | null; outputTokens: number | null; totalTokens: number | null
  reasoningTokens: number | null; reasoningKnownRuns: number
}
/** @author owlzhangfq@gmail.com */
export interface AgentReview {
  kind: AgentPurpose; reviewed: number; adopted: number; dismissed: number; awaitingReview: number; adoptionRatePercent: number | null
  comparedRuns: number; modifiedRuns: number; modificationRatePercent: number | null; confirmedFields: number; unchangedFields: number; fieldAgreementPercent: number | null
}
/** 租户级汇总，不含人员、单据和运行编号。@author owlzhangfq@gmail.com */
export interface AgentInsightsReport {
  generatedAt: string; from: string; to: string; timeZone: 'UTC'; kind: AgentPurpose | null; providerId: string | null; modelVersion: string | null; total: AgentStatistics
  groups: { kind: AgentPurpose; providerId: string | null; modelVersion: string | null; statistics: AgentStatistics }[]
  models: { providerId: string; modelVersion: string }[]; unattributedRuns: number; priceStatus: 'NOT_CONFIGURED' | 'AVAILABLE' | 'INVALID'
  costs: { providerId: string; modelVersion: string; priceVersion: string; currency: string; runs: number; amount: string }[]; unpriced: Record<string, number>; reviews: AgentReview[]
}
export interface AgentInsightsFilter { from: string; to: string; kind?: string; providerId?: string; modelVersion?: string }

export const priceStatuses = { NOT_CONFIGURED: '没有配置模型价格，不估算成本。', AVAILABLE: '', INVALID: '价格文件无法读取或内容有误，已停止估算成本。请管理员修正文件后重新查询。' } as const
export const unpricedReasons: Record<string, string> = {
  USAGE_NOT_REPORTED: '服务商没有返回用量', USAGE_INVALID: '用量没有通过校验', USAGE_TOTAL_UNEXPLAINED: '总计对不上，旧记录没有推理明细',
  PRICEBOOK_MISSING: '没有可用的价格', PRICE_NOT_FOUND: '价格文件里没有这个模型或时间段', REASONING_PRICE_MISSING: '缺少单独计费的推理单价'
}
export const failureText = (outcome: string) => usageOutcomes[outcome] ?? outcome
export const percentText = (value: number | null) => value === null ? '未知' : value.toFixed(1) + '%'
export const countText = (value: number | null) => value === null ? '未知' : new Intl.NumberFormat('zh-CN').format(value)
export const millisText = (value: number | null) => value === null ? '未知' : value < 1000 ? `${value} 毫秒` : `${(value / 1000).toFixed(1)} 秒`

const object = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value)
const has = (values: object, key: string) => Object.prototype.hasOwnProperty.call(values, key)
const count = (value: unknown) => typeof value === 'number' && Number.isSafeInteger(value) && value >= 0
const rate = (value: unknown, samples: unknown) => samples === 0 ? value === null : typeof value === 'number' && value >= 0 && value <= 100
const counts = (value: unknown) => object(value) && Object.values(value).every(count)
const purpose = (value: unknown) => typeof value === 'string' && has(usageKinds, value)
function statistics(value: unknown): boolean {
  if (!object(value) || !counts(value.failures)) return false
  if (!['runs', 'succeeded', 'failed', 'unfinished', 'executionSamples', 'queueSamples', 'reportedRuns', 'notReportedRuns', 'invalidUsageRuns', 'reasoningKnownRuns'].every(key => count(value[key]))) return false
  const finished = Number(value.succeeded) + Number(value.failed)
  return Number(value.runs) === finished + Number(value.unfinished) && finished === Number(value.reportedRuns) + Number(value.notReportedRuns) + Number(value.invalidUsageRuns)
    && rate(value.successRatePercent, finished) && [['executionP95Millis', 'executionSamples'], ['queueP95Millis', 'queueSamples'], ['inputTokens', 'reportedRuns'], ['outputTokens', 'reportedRuns'],
      ['totalTokens', 'reportedRuns'], ['reasoningTokens', 'reasoningKnownRuns']].every(([key, samples]) => value[samples] === 0 ? value[key] === null : count(value[key]))
}
function review(value: unknown): boolean {
  return object(value) && purpose(value.kind) && ['reviewed', 'adopted', 'dismissed', 'awaitingReview', 'comparedRuns', 'modifiedRuns', 'confirmedFields', 'unchangedFields'].every(key => count(value[key]))
    && Number(value.reviewed) === Number(value.adopted) + Number(value.dismissed) && rate(value.adoptionRatePercent, value.reviewed)
    && rate(value.modificationRatePercent, value.comparedRuns) && rate(value.fieldAgreementPercent, value.confirmedFields)
}
/** 分母与样本量核对不上时整份拒绝，不能把缺失显示成零。 */
export function readAgentInsights(value: unknown): AgentInsightsReport {
  const name = (row: unknown, key: string) => object(row) && (row[key] === null || typeof row[key] === 'string')
  if (!object(value) || typeof value.generatedAt !== 'string' || value.timeZone !== 'UTC' || !statistics(value.total) || !count(value.unattributedRuns)
    || !has(priceStatuses, String(value.priceStatus)) || !counts(value.unpriced)
    || !Array.isArray(value.groups) || !value.groups.every(row => object(row) && purpose(row.kind) && name(row, 'providerId') && name(row, 'modelVersion') && statistics(row.statistics))
    || !Array.isArray(value.models) || !value.models.every(row => object(row) && typeof row.providerId === 'string' && typeof row.modelVersion === 'string')
    || !Array.isArray(value.costs) || !value.costs.every(row => object(row) && ['providerId', 'modelVersion', 'priceVersion', 'currency'].every(key => typeof row[key] === 'string') && count(row.runs) && /^\d+(\.\d+)?$/.test(String(row.amount)) && typeof row.amount === 'string')
    || !Array.isArray(value.reviews) || !value.reviews.every(review)) throw new Error('统计结果格式不正确，请升级服务或稍后重试。')
  return value as unknown as AgentInsightsReport
}

/** 离线评测报告里供页面查看的部分。@author owlzhangfq@gmail.com */
export interface AgentEvaluation { status: 'EVIDENCE_ONLY' | 'PASSED' | 'BLOCKED'; cases: number; enterpriseCases: number; fieldAccuracy: number | null; labelledFields: number; riskMissRate: number | null; labelledRisks: number }
export const evaluationStatuses = { EVIDENCE_ONLY: '仅供检查：含合成样本或没有按企业验收标准评测，不代表模型可以上线', PASSED: '通过了报告中设定的企业样本门槛', BLOCKED: '没有通过评测门槛' } as const
/** 报告只在本机解析，不上传；比例必须能由样本数重新算出，没有标注样本时为未知。 */
export function readAgentEvaluation(text: string): AgentEvaluation {
  const invalid = () => new Error('不是有效的评测报告，请选择 evaluate-expense-agent.py 生成的 JSON 文件。')
  let value: unknown
  try { value = JSON.parse(text) } catch { throw invalid() }
  if (!object(value) || !has(evaluationStatuses, String(value.status)) || !object(value.metrics) || !object(value.counts) || !count(value.case_count) || !count(value.enterprise_case_count)) throw invalid()
  const metrics = value.metrics, samples = value.counts
  if (!['matched_fields', 'labelled_fields', 'risk_false_negative', 'risk_true_positive'].every(key => count(samples[key]))) throw invalid()
  const ratio = (reported: unknown, part: number, whole: number) => {
    if (part > whole || (whole === 0 ? reported !== null : typeof reported !== 'number' || Math.abs(reported - part / whole) > 1e-9)) throw invalid()
    return whole === 0 ? null : part / whole * 100
  }
  const labelledRisks = Number(samples.risk_false_negative) + Number(samples.risk_true_positive), enterprise = Number(value.enterprise_case_count) === Number(value.case_count) && Number(value.case_count) > 0
  return {
    // 即使文件自称通过，只要含有合成样本就不能显示为通过。
    status: value.status === 'PASSED' && !enterprise ? 'EVIDENCE_ONLY' : value.status as AgentEvaluation['status'], cases: Number(value.case_count), enterpriseCases: Number(value.enterprise_case_count),
    fieldAccuracy: ratio(metrics.field_accuracy, Number(samples.matched_fields), Number(samples.labelled_fields)), labelledFields: Number(samples.labelled_fields),
    riskMissRate: ratio(metrics.risk_false_negative_rate, Number(samples.risk_false_negative), labelledRisks), labelledRisks
  }
}

/**
 * 条件或账号改变后旧请求失效，失败时不保留上一次的数字。
 * @author owlzhangfq@gmail.com
 */
export class AgentInsightsQuery {
  report: AgentInsightsReport | null = null
  loading = false
  error = ''
  private generation = 0
  private controller: AbortController | null = null
  constructor(private fetchReport: (filter: AgentInsightsFilter, signal: AbortSignal) => Promise<unknown>) {}

  /** 清空结果并使迟到的响应失效。 */
  clear() { this.generation++; this.controller?.abort(); this.controller = null; this.report = null; this.loading = false; this.error = '' }

  async load(scope: string, filter: AgentInsightsFilter) {
    this.clear()
    if (!scope) return
    const generation = this.generation, controller = new AbortController()
    this.controller = controller; this.loading = true
    let timedOut = false
    const timer = setTimeout(() => { timedOut = true; controller.abort() }, 30_000)
    try {
      const report = readAgentInsights(await this.fetchReport(filter, controller.signal))
      if (generation === this.generation) this.report = report
    } catch (cause) {
      if (generation !== this.generation) return
      const failure = cause as { code?: string; message?: string }
      this.error = timedOut ? '统计超时，请缩小日期范围后重试。' : failure.code === 'AGENT_INSIGHTS_RANGE_TOO_LARGE' ? '这段日期内运行过多，请缩小范围或只选一种用途。' : failure.message ?? '统计失败，请重试。'
    } finally {
      clearTimeout(timer)
      if (generation === this.generation) { this.loading = false; this.controller = null }
    }
  }
}
