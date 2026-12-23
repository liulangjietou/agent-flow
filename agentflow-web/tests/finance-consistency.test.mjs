import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { h, reactive } from 'vue'
import { nodes, renderHost, settle, text } from './render-host.mjs'

const { api } = await import(process.env.AGENTFLOW_TEST_API)
const { consistencyText, readConsistency } = await import(process.env.AGENTFLOW_TEST_API.replace(/api\.js$/, 'financeConsistency.js'))
const { default: FinanceConsistency } = await import(process.env.AGENTFLOW_TEST_FINANCECONSISTENCYRENDERED)
const original = { ...api }
const item = (id, kind, reason, extra = {}) => ({ key: id, kind, reason, source: 'PROCUREMENT_PAYMENT', businessId: id, applicationId: 'app-' + id, businessNo: 'NO-' + id, title: '采购付款 ' + id, applicationStatus: 'APPROVED', roundNo: 1, reservedRoundNo: null,
  stage: null, operationId: null, operationStatus: null, since: '2026-12-22T00:00:00Z', attentionAt: null, overdue: false, ...extra })
const result = (items, extra = {}) => ({ observedAt: '2026-12-23T00:00:00Z', from: '2026-11-24', to: '2026-12-23', attentionAfterSeconds: 86400, incomplete: false, items, ...extra })

function panel(handler) {
  const host = renderHost(), requests = [], opened = []
  api.financeConsistency = async (filter, signal) => { requests.push({ filter, signal }); return handler(requests.length) }
  const props = reactive({ scopeKey: 'demo:finance', refreshVersion: 0, onOpen: id => opened.push(id) })
  host.mount({ setup: () => () => h(FinanceConsistency, props) })
  const check = async () => { nodes(host.root).find(node => node.tag === 'form').props.onSubmit({ preventDefault() {}, stopPropagation() {} }); await settle() }
  return Object.assign(host, { props, requests, opened, check, done() { host.close(); Object.assign(api, original) } })
}

test('每条规则都有预期、实际和建议，资金类建议不引导新建付款', () => {
  const source = readFileSync(new URL('../../agentflow-domain/src/main/java/io/agentflow/finance/FinanceConsistency.java', import.meta.url), 'utf8')
  const reasons = [...new Set([...source.matchAll(/([A-Z_]+)\(Kind\.([A-Z_]+)\)/g)].map(match => match[1]))]
  assert.equal(reasons.length, 15)
  for (const reason of reasons) {
    const value = consistencyText(item('a', 'MISMATCH', reason, { stage: 'PAYMENT', operationStatus: 'UNKNOWN', reservedRoundNo: 1 }))
    assert.ok(value.expected && value.observed && value.advice); assert.doesNotMatch(JSON.stringify(value), /未识别|undefined|null/)
  }
  assert.match(consistencyText(item('a', 'UNKNOWN_RESULT', 'RESULT_UNKNOWN', { stage: 'HOLD', operationStatus: 'UNKNOWN' })).advice, /原编号查询.*不要另外新建付款/)
  assert.match(consistencyText(item('a', 'MISMATCH', 'FUTURE')).advice, /FUTURE/)
})

test('格式不完整或结论未知时按读取失败处理', () => {
  for (const value of [null, {}, result([{ ...item('a', 'MISMATCH', 'X'), kind: 'NEW' }]), { ...result([]), incomplete: undefined }]) assert.throws(() => readConsistency(value), /格式/)
})

test('进入页面不自动检查；默认只列需要关注的单据，正常过程可按类型查看', async () => {
  const host = panel(() => result([item('wait', 'WAITING_AUTHORIZATION', 'AUTHORIZATION_PENDING'), item('late', 'PROCESSING', 'EXTERNAL_PROCESSING', { stage: 'HOLD', operationStatus: 'QUEUED', operationId: 'op-late', overdue: true }),
    item('left', 'MISMATCH', 'RESERVATION_NOT_RELEASED', { applicationStatus: 'REJECTED', reservedRoundNo: 1, operationId: 'hold-1' })]))
  try {
    await settle(); assert.equal(host.requests.length, 0)
    await host.check(); assert.equal(host.requests.length, 1); let content = text(host.root)
    assert.match(content, /第 1 轮的应付占用仍未释放/); assert.match(content, /采购付款 late/); assert.match(content, /提醒时限/); assert.match(content, /hold-1/); assert.doesNotMatch(content, /采购付款 wait/)
    await host.press(host.button('等待授权 1')); await settle(); content = text(host.root)
    assert.match(content, /尚未授权不是故障/); assert.doesNotMatch(content, /采购付款 left/)
    await host.press(host.button('打开原单据')); assert.deepEqual(host.opened, ['app-wait'])
    for (const label of ['释放占用', '重新付款', '重试']) assert.equal(nodes(host.root).some(node => node.tag === 'button' && text(node).includes(label)), false)
  } finally { host.done() }
})

test('部分单据读取失败要明确提示；失败后不保留旧结论，账号变化立即清空', async () => {
  let mode = 'partial'
  const host = panel(() => { if (mode === 'fail') throw { code: 'FINANCE_CONSISTENCY_RANGE_TOO_LARGE', message: 'raw' }; return result([], { incomplete: true }) })
  try {
    await host.check(); assert.match(text(host.root), /没有列在下面/)
    mode = 'fail'; await host.check(); assert.match(text(host.root), /缩小范围/); assert.doesNotMatch(text(host.root), /核对于|raw/)
    mode = 'partial'; await host.check(); host.props.scopeKey = 'demo:other'; await settle(); assert.doesNotMatch(text(host.root), /核对于/)
  } finally { host.done() }
})
