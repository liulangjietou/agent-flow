import test from 'node:test'
import assert from 'node:assert/strict'
import { h, reactive } from 'vue'
import { nodes, renderHost, settle, text } from './render-host.mjs'

const { api } = await import(process.env.AGENTFLOW_TEST_API)
const { default: ApplicationRecord } = await import(process.env.AGENTFLOW_TEST_APPLICATION_RECORD_CHANGES)
const originalApi = { ...api }
const schema = { schemaVersion: 1, fields: [{ key: 'approved', label: '核定金额', type: 'NUMBER', required: false }] }
const change = { id: 'c1', roundNo: 1, nodeName: '财务核定', actor: 'finance', changedAt: '2026-12-22T00:00:00Z', formSchema: schema, before: { approved: '100' }, after: { approved: '80' } }

function record(status, overrides = {}) {
  const host = renderHost(), application = { id: 'app', businessNo: 'NO-1', title: '采购申请', processKey: 'buy', definitionVersion: 1, status, version: 4, roundNo: 1, createdBy: 'alice',
    payload: { approved: '80' }, formSchema: schema, ...overrides }
  const reads = []
  Object.assign(api, { application: async () => structuredClone(application), applicationRounds: async () => [], definitionRequirements: async () => ({}),
    fieldChanges: async id => { reads.push(id); if (host.fail) throw { status: 503, message: '服务暂不可用' }; return [structuredClone(change)] },
    updateApplication: async (id, input) => { Object.assign(application, { title: input.title, payload: input.payload, version: application.version + 1 }); return structuredClone(application) } })
  const props = reactive({ applicationId: 'app', userId: 'alice', scopeKey: 'demo:alice', commentRefreshVersion: 0, pendingWrites: [], recoveryError: '' })
  host.mount({ setup: () => () => h(ApplicationRecord, props) })
  return Object.assign(host, { props, reads, title: () => nodes(host.root).find(node => node.tag === 'input' && node.props.maxlength === '256'),
    done() { host.close(); Object.assign(api, originalApi) } })
}

for (const status of ['RETURNED', 'WITHDRAWN']) {
  test(`${status}：申请人在可编辑页面核对原值、新值、节点、时间和办理人`, async () => {
    const view = record(status)
    try {
      await settle()
      assert.ok(view.title(), '仍可编辑')
      const panel = nodes(view.root).find(node => node.props.class === 'field-changes'); assert.ok(panel)
      assert.match(text(panel), /审批中修改过 1 次内容/); assert.match(text(panel), /finance · 财务核定 · 第 1 轮/); assert.match(text(panel), /2026/)
      const [before, after] = ['修改前', '修改后'].map(label => nodes(panel).find(node => node.props['aria-label'] === label))
      assert.ok(before && after)
    } finally { view.done() }
  })
}

test('读取失败可重试，不清空正在编辑的内容；保存后重读保留已显示的记录', async () => {
  const view = record('RETURNED')
  try {
    view.fail = true; await settle()
    const title = view.title(); title.value = '改过的标题'; title.listeners.input({ target: title }); await settle()
    assert.match(text(view.root), /审批修改记录：服务暂不可用/)
    view.fail = false; await view.press(view.button('重新读取'))
    assert.equal(view.title().value, '改过的标题'); assert.match(text(view.root), /审批中修改过 1 次内容/)
    view.fail = true; await view.press(view.button('保存修改'))
    assert.equal(view.reads.length, 3); assert.match(text(view.root), /服务暂不可用/); assert.match(text(view.root), /审批中修改过 1 次内容/)
  } finally { view.done() }
})

test('只读状态仍可查看，结构化业务单据不重复展示', async () => {
  const readonly = record('APPROVED')
  try { await settle(); assert.equal(readonly.title(), undefined); assert.deepEqual(readonly.reads, ['app']); assert.match(text(readonly.root), /审批中修改过 1 次内容/) } finally { readonly.done() }
  const business = record('RETURNED', { businessReference: { type: 'EXPENSE', id: 'report' } })
  try { await settle(); assert.deepEqual(business.reads, []) } finally { business.done() }
})

const fields = [{ key: 'approved', label: '核定金额', type: 'NUMBER', required: false }, { key: 'note', label: '说明', type: 'TEXT', required: false }, { key: 'gap', label: '差额', type: 'NUMBER', required: false }]
const pick = (...keys) => ({ schemaVersion: 1, fields: fields.filter(field => keys.includes(field.key)) })
const saved = (id, roundNo, nodeId, before, after, extra = {}) => ({ id, roundNo, nodeId, nodeName: nodeId === 'a' ? '财务核定' : '复核', actor: 'finance', changedAt: `2026-12-22T0${id}:00:00Z`, formSchema: pick(...Object.keys(after)), linkedFields: [], before, after, ...extra })
const history = [saved('1', 1, 'a', { approved: '100', note: '依据', gap: '0' }, { approved: '80', note: null, gap: '20' }, { linkedFields: ['gap'] }), saved('2', 1, 'b', { approved: '80' }, { approved: '70' }), saved('3', 2, 'a', { approved: '90' }, { approved: '60' })]
const submission = (roundNo, payload) => ({ roundNo, processInstanceId: 'p' + roundNo, definitionVersion: 1, title: '采购申请', payload, submittedBy: 'alice', submittedAt: `2026-12-2${roundNo}T00:00:00Z`, status: 'RETURNED', formSchema: { schemaVersion: 1, fields } })

function detailed(changes, rounds, overrides) {
  const view = record('RETURNED', { roundNo: 2, payload: { approved: '55' }, formSchema: { schemaVersion: 1, fields }, ...overrides }), requested = []
  api.fieldChanges = async () => structuredClone(changes)
  api.applicationRounds = async id => { requested.push(id); if (view.roundsFail) throw { status: 503, message: '轮次暂不可用' }; return structuredClone(rounds) }
  const panel = () => nodes(view.root).find(node => node.props.class === 'field-changes')
  const choose = async (label, value) => { const select = nodes(panel()).find(node => node.tag === 'select' && text(node.parent).startsWith(label)); select.props.onChange({ target: { value } }); await settle() }
  const row = name => text(nodes(panel()).find(node => node.tag === 'article' && node.props['aria-label'] === name)).replace(/\s+/g, ' ')
  return Object.assign(view, { requested, panel, choose, row })
}

test('按轮次和节点筛选，标明清空与自动计算的字段', async () => {
  const view = detailed(history, [])
  try {
    await settle(); const shown = () => text(view.panel()), opened = view.requested.length
    assert.match(shown(), /清空了：说明/); assert.match(shown(), /随填写自动计算：差额/); assert.match(shown(), /申请内容又有修改/)
    await view.choose('轮次', '2'); assert.doesNotMatch(shown(), /· 第 1 轮 ·/); assert.match(shown(), /· 第 2 轮 ·/)
    await view.choose('节点', 'b'); assert.match(shown(), /所选轮次和节点没有可查看的修改/)
    await view.choose('轮次', ''); assert.match(shown(), /finance · 复核 · 第 1 轮/); assert.doesNotMatch(shown(), /finance · 财务核定/)
    assert.equal(view.requested.length, opened, '不对照提交原文时不额外读取')
  } finally { view.done() }
})

test('按字段依次显示提交原文、每次保存、重新提交和当前内容', async () => {
  const view = detailed(history, [submission(2, { approved: '90' }), submission(1, { approved: '100', note: '依据', gap: '0' })])
  try {
    await settle(); const opened = view.requested.length; await view.press(view.button('按字段对照')); await settle()
    assert.equal(view.requested.length, opened + 1)
    assert.match(view.row('第 1 轮 核定金额'), /申请人提交原文 · alice.*100.*财务核定保存 · finance.*80.*复核保存.*70.*第 2 轮重新提交.*90/)
    assert.doesNotMatch(view.row('第 1 轮 核定金额'), /当前内容/)
    assert.match(view.row('第 2 轮 核定金额'), /申请人提交原文.*90.*财务核定保存.*60.*当前内容.*55/)
    assert.match(view.row('第 1 轮 说明'), /空值（null）.*已清空/); assert.match(view.row('第 1 轮 差额'), /20.*自动计算/)
  } finally { view.done() }
})

test('提交原文读取失败可以重试，保存记录照常显示；没有权限的内容不提示缺少', async () => {
  const hidden = submission(1, {}); hidden.formSchema = pick('note')
  const view = detailed([history[1]], [hidden], { roundNo: 1, formSchema: pick('note'), payload: {} })
  try {
    await settle(); view.roundsFail = true; await view.press(view.button('按字段对照')); await settle()
    assert.match(text(view.panel()), /提交原文：轮次暂不可用/); assert.match(view.row('第 1 轮 核定金额'), /70/)
    view.roundsFail = false; await view.press(view.button('重新读取')); await settle()
    assert.doesNotMatch(text(view.panel()), /暂不可用|提交原文|当前内容/)
  } finally { view.done() }
})

test('升级期间旧实例没有节点标识和联动标记，仍可查看', async () => {
  const view = detailed([change], [], { roundNo: 1, payload: { approved: '80' } })
  try { await settle(); assert.match(text(view.panel()), /finance · 财务核定/); assert.doesNotMatch(text(view.panel()), /申请内容又有修改|自动计算/) } finally { view.done() }
})
