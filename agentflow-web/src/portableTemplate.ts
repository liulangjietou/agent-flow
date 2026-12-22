import { readNotificationTexts, type NotificationTexts } from './notificationTexts.js'
import type { Graph } from './api'
import { MAX_FORM_FIELDS, MAX_FORM_OPTIONS, validateFormSchema, type FormSchema } from './formSchema.js'
import { subprocessFieldKey } from './subprocessDesigner.js'
import { MAX_RESPONSIBILITY_REFERENCE_TEXT } from './approvalResponsibilities.js'
import { MAX_DIAGRAM_COORDINATE, MAX_DIAGRAM_WAYPOINTS, nodeRectangle } from './designerLayout.js'

export const TEMPLATE_FILE_LIMIT = 1024 * 1024
export const TEMPLATE_FORMAT = 'agentflow-process-template'

/** 仅承载可编辑配置；不包含来源租户、实例、发布状态或身份凭证。@author owlzhangfq@gmail.com */
export interface PortableProcess { key: string; name: string; graph: Graph; formSchema: FormSchema | null; notificationTexts?: NotificationTexts }

function object(value: unknown, allowed: string[], required: string[], path: string): Record<string, unknown> {
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error(`${path} 必须是对象。`)
  const result = value as Record<string, unknown>
  if (Object.keys(result).some(key => !allowed.includes(key))) throw new Error(`${path} 含有不支持的属性，请使用当前平台导出的模板。`)
  if (required.some(key => !Object.prototype.hasOwnProperty.call(result, key))) throw new Error(`${path} 缺少必要属性。`)
  return result
}
function text(value: unknown, path: string, max: number, empty = false): asserts value is string {
  if (typeof value !== 'string' || (!empty && !value.trim()) || value.length > max) throw new Error(`${path} 不是有效文本（最多 ${max} 字符）。`)
}
function list(value: unknown, path: string, max: number): asserts value is unknown[] {
  if (!Array.isArray(value) || value.length > max) throw new Error(`${path} 必须是列表，最多 ${max} 项。`)
}

function readField(raw: unknown, column = false) {
      const f = object(raw, ['key', 'label', 'type', 'required', 'helpText', 'maxLength', 'minimum', 'maximum', 'options', 'columns', 'maxRows', 'sensitive', 'nodeAccess', 'visibleWhen', 'calculation'], ['key', 'label', 'type', 'required'], '字段')
      text(f.key, '字段标识', 64); text(f.label, '字段名称', 128)
      if (typeof f.required !== 'boolean') throw new Error('字段必填配置必须是布尔值。')
      if (f.helpText != null) text(f.helpText, '填写提示', 1000, true)
      if (f.options != null) {
        list(f.options, '字段选项', MAX_FORM_OPTIONS)
        if (!['SELECT', 'MULTI_SELECT'].includes(String(f.type)) && f.options.length) throw new Error('只有单选和多选字段可以配置选项。')
        for (const rawOption of f.options) {
          const option = object(rawOption, ['value', 'label'], ['value', 'label'], '选项')
          text(option.value, '选项保存值', 128); text(option.label, '选项名称', 128)
        }
      }
      if (f.visibleWhen != null) text(f.visibleWhen, '显示条件', 4000)
      if (f.calculation != null) {
        const calculation = object(f.calculation, ['operation', 'operands', 'scale'], ['operation', 'operands'], '自动计算')
        text(calculation.operation, '计算方式', 16); list(calculation.operands, '计算来源', 20)
        for (const operand of calculation.operands) text(operand, '计算来源', 129)
      }
      if (column && (f.type === 'TABLE' || f.columns != null)) throw new Error('明细列不能嵌套明细。')
      if (f.columns != null) {
        list(f.columns, '明细列', 20)
        for (const child of f.columns) readField(child, true)
      }
    }

/** 文件边界只校验表示和白名单；图连通性、条件与审批人仍由现有服务端校验。 */
function process(value: unknown, version: 1 | 2): PortableProcess {
  const fields = ['key', 'name', 'graph', 'formSchema', ...(version === 2 ? ['notificationTexts'] : [])]
  const p = object(value, fields, fields, '流程')
  if (version === 2) p.notificationTexts = readNotificationTexts(p.notificationTexts)
  text(p.key, '来源流程标识', 128); text(p.name, '流程名称', 128)
  const g = object(p.graph, ['nodes', 'edges', 'conditionLanguageVersion', 'riskPolicy'], ['nodes', 'edges'], '流程图')
  if (g.conditionLanguageVersion !== undefined && g.conditionLanguageVersion !== 1 && g.conditionLanguageVersion !== 2) throw new Error('条件语言版本不受支持。')
  if (g.riskPolicy != null) {
    const policy = object(g.riskPolicy, ['rules'], ['rules'], '风险策略')
    list(policy.rules, '风险规则', 10)
    if (!policy.rules.length) throw new Error('风险策略必须包含规则，未配置时请移除策略。')
    const ids = new Set<string>()
    for (const rawRule of policy.rules) {
      const rule = object(rawRule, ['id', 'label', 'level', 'condition'], ['id', 'label', 'level', 'condition'], '风险规则')
      text(rule.id, '风险规则标识', 64); text(rule.label, '风险公开说明', 120); text(rule.condition, '风险条件', 4000)
      if (!/^[A-Za-z][A-Za-z0-9_-]{0,63}$/.test(rule.id) || ids.has(rule.id)) throw new Error('风险规则标识必须合法且唯一。')
      if (/[\u0000-\u001f\u007f-\u009f]/.test(rule.label)) throw new Error('风险公开说明不能包含控制字符。')
      if (!['LOW', 'MEDIUM', 'HIGH'].includes(rule.level as string)) throw new Error('风险命中等级只能为低、中、高。')
      ids.add(rule.id)
    }
  }
  list(g.nodes, '节点', 200); list(g.edges, '连线', 400)
  for (const raw of g.nodes) {
    const n = object(raw, ['id', 'name', 'type', 'properties'], ['id', 'name', 'type', 'properties'], '节点')
    text(n.id, '节点标识', 128); text(n.name, '节点名称', 256)
    if (!['START', 'END', 'USER_TASK', 'COPY', 'TIMER_WAIT', 'EVENT_WAIT', 'SERVICE_TASK', 'SUB_PROCESS', 'EXCLUSIVE_GATEWAY', 'PARALLEL_GATEWAY'].includes(n.type as string)) throw new Error('模板包含当前版本不支持的节点类型。')
    const inputs = n.type === 'SUB_PROCESS' && n.properties && typeof n.properties === 'object'
      ? Object.keys(n.properties).filter(key => key.startsWith('subprocessInput.') && subprocessFieldKey(key.slice('subprocessInput.'.length))) : []
    const serviceInputs = n.type === 'SERVICE_TASK' && n.properties && typeof n.properties === 'object'
      ? Object.keys(n.properties).filter(key => key.startsWith('serviceInput.') && /^[A-Za-z][A-Za-z0-9_]{0,63}$/.test(key.slice('serviceInput.'.length))) : []
    if (serviceInputs.length > 16) throw new Error('服务任务最多映射 16 个参数。')
    if (inputs.length > 50) throw new Error('子流程最多映射 50 个输入字段。')
    const properties = object(n.properties, n.type === 'SERVICE_TASK' ? ['x', 'y', 'serviceOperationKey', 'serviceOperationVersion', 'serviceContractDigest', ...serviceInputs] : ['x', 'y', 'assigneeRule', 'recipientRule', 'approvalMode', 'approvalPercentage', 'rejectionPolicy', 'excludeApplicant', 'differentApproverFrom', 'expenseStage', 'expenseSelfApproval', 'expenseDuplicateApproval', 'expenseSplitRisk', 'expenseSplitWindowDays', 'expenseSplitThreshold', 'expenseSplitCurrency', 'expenseSplitRouting', 'timerDelaySeconds', 'eventContractKey', 'eventContractVersion',
      'deadlineCalendarId', 'deadlineCalendarRevision', 'deadlineWorkingMinutes', 'escalationWorkingMinutes', 'escalationRecipientRule', ...(n.type === 'SUB_PROCESS' ? ['subprocessKey', 'subprocessVersion', ...inputs] : [])], [], '节点配置')
    for (const [key, value] of Object.entries(properties)) {
      text(value, `节点配置 ${key}`, key === 'differentApproverFrom' ? MAX_RESPONSIBILITY_REFERENCE_TEXT : 256)
      if (serviceInputs.includes(key) && !/^[A-Za-z][A-Za-z0-9_]{0,63}$/.test(value as string)) throw new Error('服务参数只能引用表单字段标识。')
      if (inputs.includes(key) && !subprocessFieldKey(value)) throw new Error('子流程输入只能引用父表单字段标识，不能使用路径或表达式。')
      if ((key === 'x' || key === 'y') && (!Number.isFinite(Number(value)) || Number(value) < 0 || Number(value) > 1_000_000)) throw new Error('节点位置必须在 0 至 1000000 之间。')
    }
    const box = nodeRectangle({ type: n.type as string, x: Number(properties.x ?? 0), y: Number(properties.y ?? 0) })
    if (box.x + box.width > MAX_DIAGRAM_COORDINATE || box.y + box.height > MAX_DIAGRAM_COORDINATE) throw new Error('节点外框超过布局边界。')
  }
  for (const raw of g.edges) {
    const e = object(raw, ['id', 'source', 'target', 'condition', 'defaultBranch', 'waypoints'], ['id', 'source', 'target', 'condition', 'defaultBranch'], '连线')
    for (const key of ['id', 'source', 'target']) text(e[key], '连线标识', 128)
    text(e.condition, '分支条件', 4000, true)
    if (typeof e.defaultBranch !== 'boolean') throw new Error('默认分支必须是布尔值。')
    if (e.waypoints !== undefined) {
      list(e.waypoints, '连线拐点', MAX_DIAGRAM_WAYPOINTS)
      if (e.waypoints.length === 1) throw new Error('连线至少需要两个拐点，缺省布局使用空列表。')
      for (const rawPoint of e.waypoints) {
        const point = object(rawPoint, ['x', 'y'], ['x', 'y'], '连线拐点')
        if ([point.x, point.y].some(value => typeof value !== 'number' || !Number.isFinite(value) || value < 0 || value > MAX_DIAGRAM_COORDINATE)) throw new Error('连线拐点必须是布局范围内的数值。')
      }
    }
  }
  if (p.formSchema !== null) {
    const schema = object(p.formSchema, ['schemaVersion', 'fields'], ['schemaVersion', 'fields'], '表单')
    list(schema.fields, '表单字段', MAX_FORM_FIELDS)
    for (const raw of schema.fields) readField(raw)
    const errors = validateFormSchema(p.formSchema as FormSchema)
    const messages = [...errors.schema, ...errors.fields.flatMap(field => Object.values(field))]
    if (messages.length) throw new Error(`表单配置无效：${messages[0]}`)
  }
  return p as unknown as PortableProcess
}

/** 读取 UTF-8 JSON 模板；未知版本、未知配置和超限内容整份拒绝，不静默丢弃。 */
export function parsePortableTemplate(raw: string): PortableProcess {
  if (new TextEncoder().encode(raw).byteLength > TEMPLATE_FILE_LIMIT) throw new Error('模板文件不能超过 1 MiB。')
  let value: unknown
  try { value = JSON.parse(raw.replace(/^\uFEFF/, '')) } catch { throw new Error('无法读取 JSON，请选择平台导出的流程模板。') }
  const envelope = object(value, ['format', 'formatVersion', 'process'], ['format', 'formatVersion', 'process'], '模板文件')
  if (envelope.format !== TEMPLATE_FORMAT || (envelope.formatVersion !== 1 && envelope.formatVersion !== 2)) throw new Error('模板格式或版本不受支持，请使用当前平台导出的模板。')
  return process(envelope.process, envelope.formatVersion as 1 | 2)
}

/** 显式选择配置字段，导出当前设计而非定义响应、租户信息或业务数据。 */
export function serializePortableTemplate(input: PortableProcess): string {
  const raw = JSON.stringify({ format: TEMPLATE_FORMAT, formatVersion: input.notificationTexts === undefined ? 1 : 2, process: {
    key: input.key, name: input.name, graph: input.graph, formSchema: input.formSchema,
    ...(input.notificationTexts === undefined ? {} : { notificationTexts: input.notificationTexts })
  } }, null, 2) + '\n'
  parsePortableTemplate(raw)
  return raw
}

/** 文件读取和租户预检共用代次；换文件、离开页面或取消后丢弃迟到结果。@author owlzhangfq@gmail.com */
export class PortableTemplateReview {
  value: PortableProcess | null = null
  loading = false
  reviewed = false
  errors: string[] = []
  error = ''
  private generation = 0
  private controller: AbortController | null = null

  constructor(private validate: (graph: Graph, schema: FormSchema | null, signal: AbortSignal, key?: string) => Promise<{ errors: string[] }>) {}

  /** 清空文件及预检；不触及设计器内容和持久化状态。 */
  clear() {
    this.invalidateCheck()
    this.value = null
  }

  /** 目标流程标识改变后保留已读文件，但原检查结果与迟到响应不能继续放行。 */
  invalidateCheck() {
    this.generation++; this.controller?.abort(); this.controller = null
    this.loading = false; this.reviewed = false; this.errors = []; this.error = ''
  }

  /** 文件选择并不会创建或覆盖草稿。 */
  async read(file: Pick<File, 'size' | 'text'>) {
    this.clear()
    const generation = this.generation
    this.loading = true
    try {
      if (file.size > TEMPLATE_FILE_LIMIT) throw new Error('模板文件不能超过 1 MiB。')
      const raw = await file.text()
      if (generation !== this.generation) return
      this.value = parsePortableTemplate(raw)
      return this.value
    } catch (cause) {
      if (generation === this.generation) this.error = cause instanceof Error ? cause.message : '读取文件失败，请重新选择。'
    } finally { if (generation === this.generation) this.loading = false }
  }

  /** 复用服务端结构校验与当前租户身份目录，不产生定义或引擎实例。 */
  async check(key?: string) {
    if (!this.value || this.loading) return
    const generation = this.generation, controller = new AbortController(), value = this.value
    this.controller = controller; this.loading = true; this.reviewed = false; this.errors = []; this.error = ''
    let timeout: ReturnType<typeof setTimeout> | undefined
    try {
      const result = await Promise.race([
        this.validate(value.graph, value.formSchema, controller.signal, key),
        new Promise<never>((_, reject) => { timeout = setTimeout(() => { controller.abort(); reject(new Error('检查超时，请重试检查。')) }, 12_000) })
      ])
      if (generation === this.generation) { this.errors = result.errors; this.reviewed = true }
    } catch (cause) {
      if (generation === this.generation) this.error = (cause as { message?: string })?.message ?? '检查失败，请重试。'
    } finally { clearTimeout(timeout); if (generation === this.generation) { this.loading = false; this.controller = null } }
  }

  /** 缺失租户引用、区间遗漏或缺少审批路径允许创建待配置草稿，发布仍须重新通过检查。 */
  get canImport() {
    const repairable = ['COPY_RECIPIENT_UNAVAILABLE:', 'ESCALATION_RECIPIENT_UNAVAILABLE:', 'ASSIGNEE_NOT_AVAILABLE:', 'FORM_ASSIGNEE_OPTION_UNAVAILABLE:', 'DEADLINE_CALENDAR_UNAVAILABLE:', 'BRANCH_COVERAGE_GAP:', 'APPROVAL_PATH_REQUIRED:']
    return this.reviewed && !!this.value && !this.loading && this.errors.every(error => repairable.some(prefix => error.startsWith(prefix)))
  }
}
