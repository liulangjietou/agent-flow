import type { OperationsFilter } from './approvalOperations'

/** 分位数只来自 samples 个已批准轮次，没有样本时缺省。@author owlzhangfq@gmail.com */
export interface EfficiencyRounds {
  rounds: number; samples: number; p50Seconds?: number; p90Seconds?: number
  returned: number; rejected: number; terminated: number; inApproval: number; invalidTiming: number
}
/** 办理一次指节点从激活到得出结论，会签不累加成员。@author owlzhangfq@gmail.com */
export interface EfficiencyNode {
  processKey: string; definitionVersion: number; nodeId: string; nodeName?: string; visits: number; applications: number; repeatVisits: number
  samples: number; p50Seconds?: number; p90Seconds?: number; unfinished: number; terminated: number; unrecorded: number; invalidTiming: number
}
/** 当前等待节点结论的申请，与提交日期无关。@author owlzhangfq@gmail.com */
export interface EfficiencyWaitingNode {
  processKey: string; definitionVersion: number; nodeId: string; nodeName?: string; approvals: number; tasks: number
  p50Seconds: number; p90Seconds: number; oldestStartedAt: string; oldestSeconds: number
}
/** @author owlzhangfq@gmail.com */
export interface EfficiencyReport {
  generatedAt: string; from: string; to: string; timeZone: 'UTC'; processKey: string; definitionVersion?: number; organization: string; total: EfficiencyRounds
  versions: { processKey: string; definitionVersion: number; span: EfficiencyRounds }[]; moreVersions: boolean
  organizations: { legalEntityName?: string; departmentName?: string; span: EfficiencyRounds }[]; moreOrganizations: boolean
  roundNumbers: { roundNo: number; andAbove: boolean; span: EfficiencyRounds }[]
  nodes: EfficiencyNode[]; moreNodes: boolean; unverifiedRounds: number; unrecordedHistoricalRounds: number
  backlog: { approvals: number; tasks: number; pausedApprovals: number; nodes: EfficiencyWaitingNode[]; moreNodes: boolean }
}
/** @author owlzhangfq@gmail.com */
export interface WaitingApproval { applicationId: string; businessNo: string; title: string; roundNo: number; startedAt: string; waitingSeconds: number; openTasks: number }
/** @author owlzhangfq@gmail.com */
export interface WaitingPage { generatedAt: string; items: WaitingApproval[]; more: boolean }
/** @author owlzhangfq@gmail.com */
export interface WaitingFilter { processKey: string; definitionVersion: number; nodeId: string; organization?: string; afterStartedAt?: string; afterId?: string }

const TIMEOUT_MILLIS = 30_000
const object = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value)
const count = (value: unknown): value is number => typeof value === 'number' && Number.isSafeInteger(value) && value >= 0
const counts = (value: Record<string, unknown>, keys: string[]) => keys.every(key => count(value[key]))
const sum = (value: Record<string, unknown>, keys: string[]) => keys.reduce((total, key) => total + Number(value[key]), 0)
const optionalText = (value: unknown) => value == null || typeof value === 'string'
const moment = (value: unknown) => typeof value === 'string' && Number.isFinite(Date.parse(value))
const list = (value: unknown, valid: (row: Record<string, unknown>) => boolean) => Array.isArray(value) && value.every(row => object(row) && valid(row))
const percentiles = (value: Record<string, unknown>) => value.samples === 0 ? value.p50Seconds == null && value.p90Seconds == null
  : count(value.p50Seconds) && count(value.p90Seconds) && value.p50Seconds <= value.p90Seconds
const ROUND_PARTS = ['samples', 'returned', 'rejected', 'terminated', 'inApproval', 'invalidTiming']
const NODE_PARTS = ['samples', 'unfinished', 'terminated', 'unrecorded', 'invalidTiming']
const rounds = (value: unknown) => object(value) && counts(value, ['rounds', ...ROUND_PARTS]) && value.rounds === sum(value, ROUND_PARTS) && percentiles(value)
const nodeKey = (row: Record<string, unknown>) => typeof row.processKey === 'string' && count(row.definitionVersion) && typeof row.nodeId === 'string' && optionalText(row.nodeName)
const formatError = () => new Error('统计结果格式不正确，请升级服务或稍后重试。')

/** 各类结果合计与总数对不上时整份拒绝，不把缺失显示成零。 */
export function readApprovalEfficiency(value: unknown): EfficiencyReport {
  if (!object(value) || !moment(value.generatedAt) || value.timeZone !== 'UTC' || !counts(value, ['unverifiedRounds', 'unrecordedHistoricalRounds']) || !rounds(value.total)
    || !list(value.versions, row => typeof row.processKey === 'string' && count(row.definitionVersion) && rounds(row.span))
    || !list(value.organizations, row => optionalText(row.legalEntityName) && optionalText(row.departmentName) && rounds(row.span))
    || !list(value.roundNumbers, row => count(row.roundNo) && typeof row.andAbove === 'boolean' && rounds(row.span))
    || !list(value.nodes, row => nodeKey(row) && counts(row, ['visits', 'applications', 'repeatVisits', ...NODE_PARTS]) && row.visits === sum(row, NODE_PARTS)
      && row.visits === sum(row, ['applications', 'repeatVisits']) && percentiles(row))
    || !object(value.backlog) || !counts(value.backlog, ['approvals', 'tasks', 'pausedApprovals'])
    || !list(value.backlog.nodes, row => nodeKey(row) && counts(row, ['approvals', 'tasks', 'p50Seconds', 'p90Seconds', 'oldestSeconds']) && moment(row.oldestStartedAt))) throw formatError()
  return value as unknown as EfficiencyReport
}

/** 只接受能继续翻页、能打开申请的明细。 */
export function readWaitingPage(value: unknown): WaitingPage {
  if (!object(value) || !moment(value.generatedAt) || typeof value.more !== 'boolean'
    || !list(value.items, row => ['applicationId', 'businessNo', 'title'].every(key => typeof row[key] === 'string') && counts(row, ['roundNo', 'waitingSeconds', 'openTasks']) && moment(row.startedAt))) throw formatError()
  return value as unknown as WaitingPage
}

/**
 * 条件、账号或节点改变后旧请求失效，失败时不保留旧数字；继续读取失败则保留已读明细供重试。
 * @author owlzhangfq@gmail.com
 */
export class ApprovalEfficiencyQuery {
  report: EfficiencyReport | null = null
  loading = false
  error = ''
  node: EfficiencyWaitingNode | null = null
  items: WaitingApproval[] = []
  more = false
  waitingLoaded = false
  waitingLoading = false
  waitingError = ''
  private controller: AbortController | null = null
  private waitingController: AbortController | null = null
  constructor(private fetchReport: (filter: OperationsFilter, signal: AbortSignal) => Promise<unknown>, private fetchWaiting: (filter: WaitingFilter, signal: AbortSignal) => Promise<unknown>) {}

  /** 清空统计与明细，并使迟到的响应失效。 */
  clear() { this.controller?.abort(); this.controller = null; this.report = null; this.loading = false; this.error = ''; this.close() }

  /** 收起节点明细。 */
  close() {
    this.waitingController?.abort(); this.waitingController = null; this.node = null; this.items = []; this.more = false
    this.waitingLoaded = false; this.waitingLoading = false; this.waitingError = ''
  }

  async load(scope: string, filter: OperationsFilter) {
    this.clear()
    if (!scope) return
    const controller = new AbortController()
    this.controller = controller; this.loading = true
    const result = await this.request(controller, async signal => readApprovalEfficiency(await this.fetchReport({ ...filter }, signal)))
    if (this.controller !== controller) return
    this.controller = null; this.loading = false
    if (result.error) this.error = result.error
    else this.report = result.value!
  }

  /** 打开一个节点当前等待的申请。 */
  open(node: EfficiencyWaitingNode) { this.close(); this.node = node; return this.next() }

  /** 从最后一项之后继续读取。 */
  async next() {
    const node = this.node, report = this.report
    if (!node || !report || this.waitingLoading) return
    const controller = new AbortController(), last = this.items[this.items.length - 1]
    this.waitingController = controller; this.waitingLoading = true; this.waitingError = ''
    const filter: WaitingFilter = { processKey: node.processKey, definitionVersion: node.definitionVersion, nodeId: node.nodeId, organization: report.organization,
      ...(last ? { afterStartedAt: last.startedAt, afterId: last.applicationId } : {}) }
    const result = await this.request(controller, async signal => readWaitingPage(await this.fetchWaiting(filter, signal)))
    if (this.waitingController !== controller) return
    this.waitingController = null; this.waitingLoading = false
    if (result.error) { this.waitingError = result.error; return }
    const known = new Set(this.items.map(item => item.applicationId))
    this.items = [...this.items, ...result.value!.items.filter(item => !known.has(item.applicationId))]
    this.more = result.value!.more; this.waitingLoaded = true
  }

  private async request<T>(controller: AbortController, read: (signal: AbortSignal) => Promise<T>): Promise<{ value?: T; error?: string }> {
    let timedOut = false
    const timer = setTimeout(() => { timedOut = true; controller.abort() }, TIMEOUT_MILLIS)
    try {
      const value = await read(controller.signal)
      return timedOut ? { error: '统计超时，请缩小日期范围后重试。' } : { value }
    } catch (cause) {
      return { error: timedOut ? '统计超时，请缩小日期范围后重试。' : (cause as { message?: string }).message || '统计查询失败，请重试。' }
    } finally { clearTimeout(timer) }
  }
}
