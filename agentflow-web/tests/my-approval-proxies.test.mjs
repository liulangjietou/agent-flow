import test from 'node:test'
import assert from 'node:assert/strict'
import { createRenderer, reactive } from 'vue'
const { default: Page } = await import(process.env.AGENTFLOW_TEST_MYAPPROVALPROXIESPANEL)
const { api } = await import(process.env.AGENTFLOW_TEST_API)
const rules = await import(process.env.AGENTFLOW_TEST_APPROVAL_PROXIES)
const originalApi = { ...api }
const settle = () => new Promise(resolve => setImmediate(resolve))
const renderer = createRenderer({ createComment: () => ({}), insert() {}, remove() {}, parentNode: () => null, nextSibling: () => null })
const id = n => `00000000-0000-4000-8000-00000000000${n}`
const row = (principal = id(1), substitute = id(2)) => ({
  proxy: { id: id(9), definitionId: id(5), scope: 'PROCESS', principalId: principal, substituteId: substitute, startsAt: '2026-12-22T00:00:00Z', endsAt: '2027-12-22T00:00:00Z', reason: '年假', createdBy: 'me', createdAt: '2026-12-22T00:00:00Z', revision: 1 },
  status: 'ACTIVE', observedAt: '2026-12-22T01:00:00Z', processKey: 'leave', definitionVersion: 1, definitionName: '请假',
  principal: { id: principal, subject: 'a', displayName: '甲', approvalEligible: true }, substitute: { id: substitute, subject: 'b', displayName: '乙', approvalEligible: true }
})
const page = (items = [], canCreate = true) => ({ canCreate, personId: id(1), items, nextAfterId: null, observedAt: '2026-12-22T01:00:00Z' })
const options = { people: [{ id: id(2), displayName: '乙' }], processes: [{ definitionId: id(5), key: 'leave', name: '请假', version: 1 }] }
function mount() {
  const props = reactive({ scopeKey: 'demo:me', refreshVersion: 0, locked: false })
  const app = renderer.createApp({ ...Page, setup: (_, context) => Page.setup(props, context), render: () => null }, { ...props })
  const instance = app.mount({})
  return { props, state: instance.$.setupState, close() { app.unmount(); Object.assign(api, originalApi) } }
}

test('选齐流程、代理人、期限和原因后才能设置，默认覆盖全部版本', async () => {
  const sent = []
  api.myApprovalProxies = async () => page(); api.myApprovalProxyOptions = async () => options
  api.createMyApprovalProxy = async body => { sent.push(body); return { proxyId: id(9), revision: 1 } }
  const p = mount()
  try {
    await settle(); await settle(); await p.state.create(); assert.equal(sent.length, 0)
    Object.assign(p.state.form, { definitionId: id(5), substituteId: id(2), startsLocal: '2098-01-02T09:00', endsLocal: '2098-01-01T09:00', reason: ' 年假 ' })
    assert.match(p.state.inputError, /晚于/); p.state.form.endsLocal = '2098-01-05T18:00'; assert.equal(p.state.inputError, '')
    await p.state.create()
    assert.equal(sent.length, 1); assert.equal(sent[0].scope, 'PROCESS'); assert.equal(sent[0].reason, '年假'); assert.equal('principalId' in sent[0], false)
    assert.match(p.state.notice, /已设置/); assert.equal(p.state.form.definitionId, '')
  } finally { p.close() }
})

test('只能撤销本人授权；未开放自助时不读取可选人员', async () => {
  let reads = 0; const sent = []
  api.myApprovalProxies = async () => page([row(), { ...row(id(3), id(1)), proxy: { ...row(id(3), id(1)).proxy, id: id(8) } }], false)
  api.myApprovalProxyOptions = async () => { reads++; return options }
  api.revokeMyApprovalProxy = async (...args) => { sent.push(args); return { proxyId: id(9), revision: 2 } }
  const p = mount()
  try {
    await settle(); assert.equal(reads, 0)
    assert.deepEqual(p.state.rows.map(p.state.revocable), [true, false])
    await p.state.revoke(p.state.rows[0]); assert.equal(sent.length, 0)
    p.state.revokeReason = '返岗'; await p.state.revoke(p.state.rows[0])
    assert.deepEqual(sent, [[id(9), { expectedRevision: 1, reason: '返岗' }]])
  } finally { p.close() }
})

test('读取结果必须完整；旧记录没有范围字段时按单一版本处理', () => {
  assert.equal(rules.readMyApprovalProxyPage(page([row()])).items[0].proxy.scope, 'PROCESS')
  const { scope: _, ...legacy } = row().proxy
  assert.equal(rules.readApprovalProxy({ ...row(), proxy: legacy }).proxy.scope, 'VERSION')
  assert.throws(() => rules.readApprovalProxy({ ...row(), proxy: { ...row().proxy, scope: 'ALL' } }))
  assert.throws(() => rules.readMyApprovalProxyPage({ ...page(), canCreate: 'yes' }))
  assert.throws(() => rules.validateApprovalProxyReceipt({ proxyId: id(8), revision: 2 }, `/my-approval-proxies/${id(9)}/revoke`, '{"expectedRevision":1}'))
})
