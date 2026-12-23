/** 诊断类型；WAITING 是正常等待，默认不列出。@author owlzhangfq@gmail.com */
export type DiagnosisKind = 'NO_APPROVER' | 'OVERDUE' | 'STATE_MISMATCH' | 'UNVERIFIED' | 'WAITING'
/** 只对应已有的处置入口。@author owlzhangfq@gmail.com */
export type DiagnosisAction = 'REASSIGN' | 'URGE' | 'INSTANCE_CONTROL'
/** 服务端按查询时事实得出的一项结论。@author owlzhangfq@gmail.com */
export interface DiagnosisItem {
  key: string; kind: DiagnosisKind; reason: string; applicationId: string; businessNo: string; title: string; processKey: string; definitionVersion: number; roundNo: number
  nodeId?: string | null; nodeName?: string | null; taskId?: string | null; assignee?: string | null; approvers: string[]; approverCount: number
  since: string; dueAt?: string | null; relatedApplicationId?: string | null; actions: DiagnosisAction[]; nextUrgeAt?: string | null
}
/** nextCursor 存在时表示还有申请没有检查，即使本页没有结果。@author owlzhangfq@gmail.com */
export interface DiagnosisPage { observedAt: string; items: DiagnosisItem[]; scannedApplications: number; nextCursor?: string | null }
/** 日期为本轮提交的 UTC 自然日。@author owlzhangfq@gmail.com */
export interface DiagnosisFilter { kind?: DiagnosisKind; processKey?: string; definitionVersion?: number; from?: string; to?: string }

export const diagnosisKinds: Record<DiagnosisKind, string> = {
  NO_APPROVER: '无人可办', OVERDUE: '已超时', STATE_MISMATCH: '状态不一致', UNVERIFIED: '待核实', WAITING: '正常等待'
}
export const diagnosisActions: Record<DiagnosisAction, string> = { REASSIGN: '改派待办', URGE: '催办', INSTANCE_CONTROL: '恢复或终止实例' }
const REASONS: Record<string, string> = {
  ASSIGNEE_INELIGIBLE: '当前办理人已停用或失去审批资格。', NO_CANDIDATE: '任务没有办理人，也没有候选人。', CANDIDATES_INELIGIBLE: '候选人或候选角色中没有有效审批人。',
  RESPONSIBILITY_EXCLUDED: '有效候选人都被职责分离规则排除，不能办理。', TASK_OVERDUE: '已超过记录的办理期限，仍有人可以办理。',
  ROUND_MISSING: '申请在审，但找不到当前审批轮次。', ROUND_ENDED: '申请在审，但当前轮次已经结束。', INSTANCE_MISSING: '申请在审，但流程实例已不存在。',
  INSTANCE_MISBOUND: '流程实例与申请、轮次或版本不匹配。', PARENT_ENDED: '父申请已结束，子申请仍在审。', CHILDREN_ENDED: '子流程均已结束，父申请没有继续推进。',
  TIMER_FAILED: '定时等待执行失败，不会自行继续。', SERVICE_REJECTED: '外部服务已拒绝或取消，流程不会自行继续。',
  DIRECTORY_UNRESOLVED: '当前目录不能列全该角色的成员，不能判断是否有人可办。', PROXY_MAY_ACT: '原候选人受职责限制，但存在有效代理，请核对代理是否可以办理。',
  SERVICE_UNKNOWN: '外部服务结果未知，请先查询原操作，不要重复发起。', NO_KNOWN_ACTIVITY: '没有找到待办或已知的等待原因。', EVIDENCE_UNREADABLE: '审批数据无法读取，请核对服务日志。',
  PAUSED: '流程已由管理员暂停。', TIMER: '等待到达设定时间。', EVENT: '等待外部事件。', SERVICE_TASK: '等待外部服务完成。', CHILD_PROCESS: '等待子流程完成。'
}
/** 新增原因先由服务端发布时，旧页面仍给出可核对的代码。 */
export const diagnosisReason = (reason: string) => REASONS[reason] ?? `未识别的原因：${reason}`

/** 在发出查询前给出可修正的表单错误，权威校验仍在服务端。 */
export function diagnosisFilter(kind: string, processKey: string, version: string, from: string, to: string): DiagnosisFilter {
  const key = processKey.trim(), number = String(version ?? '').trim()
  if (number && (!key || !/^[1-9]\d*$/.test(number) || Number(number) > 2_147_483_647)) throw new Error('请先填写流程标识，再输入有效的正整数版本。')
  if (from && to && from > to) throw new Error('开始日期不能晚于结束日期。')
  return { ...(kind ? { kind: kind as DiagnosisKind } : {}), ...(key ? { processKey: key } : {}), ...(number ? { definitionVersion: Number(number) } : {}), ...(from ? { from } : {}), ...(to ? { to } : {}) }
}

/** 缺少必要字段时不展示半份结论，避免把读取问题当成“没有异常”。 */
export function readDiagnosisPage(value: unknown): DiagnosisPage {
  const page = value as DiagnosisPage | null
  if (!page || !Array.isArray(page.items) || typeof page.observedAt !== 'string' || !Number.isInteger(page.scannedApplications)
      || page.items.some(item => !item || typeof item.key !== 'string' || typeof item.applicationId !== 'string' || !diagnosisKinds[item.kind] || !Array.isArray(item.actions) || !Array.isArray(item.approvers))) {
    throw new Error('诊断结果格式不正确，请升级服务或稍后重试。')
  }
  return page
}

/**
 * 分批检查的结果集合。账号或筛选改变后旧请求失效；继续检查失败时保留已有结果和原位置。
 * @author owlzhangfq@gmail.com
 */
export class ApprovalDiagnosisQuery {
  items: DiagnosisItem[] = []
  scanned = 0
  observedAt = ''
  loaded = false
  loading = false
  error = ''
  nextCursor = ''
  private filter: DiagnosisFilter = {}
  private generation = 0
  private controller: AbortController | null = null
  constructor(private fetchPage: (filter: DiagnosisFilter & { cursor?: string }, signal: AbortSignal) => Promise<DiagnosisPage>) {}

  /** 清空结果并使迟到的响应失效。 */
  clear() {
    this.generation++; this.controller?.abort(); this.controller = null
    this.items = []; this.scanned = 0; this.observedAt = ''; this.loaded = false; this.loading = false; this.error = ''; this.nextCursor = ''
  }

  /** 从头检查；处置完成后也重新从头读取，不在本地猜测结果。 */
  async load(scope: string, filter: DiagnosisFilter) {
    this.clear()
    if (!scope) return
    this.filter = { ...filter }
    await this.fetch('')
  }

  /** 从上次位置继续，重复点击不会产生第二个请求。 */
  async more() { if (!this.loading && this.nextCursor) await this.fetch(this.nextCursor) }

  private async fetch(cursor: string) {
    const generation = this.generation, controller = new AbortController()
    this.controller = controller; this.loading = true; this.error = ''
    let timedOut = false
    const timer = setTimeout(() => { timedOut = true; controller.abort() }, 15_000)
    try {
      const page = readDiagnosisPage(await this.fetchPage({ ...this.filter, ...(cursor ? { cursor } : {}) }, controller.signal))
      if (generation !== this.generation) return
      const known = new Set(this.items.map(item => item.key))
      this.items = [...this.items, ...page.items.filter(item => !known.has(item.key))]
      this.scanned += page.scannedApplications; this.observedAt = page.observedAt; this.nextCursor = page.nextCursor ?? ''; this.loaded = true
    } catch (cause) {
      if (generation === this.generation) this.error = timedOut ? '检查超时，请缩小流程或日期范围后重试。' : (cause as { message?: string }).message ?? '检查失败，请重试。'
    } finally {
      clearTimeout(timer)
      if (generation === this.generation) { this.loading = false; this.controller = null }
    }
  }
}
