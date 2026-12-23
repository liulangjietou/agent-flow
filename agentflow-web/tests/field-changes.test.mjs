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
