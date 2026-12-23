import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { h, reactive } from 'vue'
import { nodes, renderHost, settle, text } from './render-host.mjs'

const { api } = await import(process.env.AGENTFLOW_TEST_API)
const load = name => import(process.env.AGENTFLOW_TEST_API.replace(/api\.js$/, name + '.js'))
const { readAgentEvaluation, readAgentInsights, unpricedReasons } = await load('agentInsights')
const { usageAdvice, usageOutcomes } = await load('expenseHandling')
const { default: AgentInsights } = await import(process.env.AGENTFLOW_TEST_AGENTINSIGHTSRENDERED)
const original = { ...api }
const stats = (extra = {}) => ({ runs: 0, succeeded: 0, failed: 0, unfinished: 0, successRatePercent: null, failures: {}, executionP95Millis: null, executionSamples: 0, queueP95Millis: null, queueSamples: 0,
  reportedRuns: 0, notReportedRuns: 0, invalidUsageRuns: 0, inputTokens: null, outputTokens: null, totalTokens: null, reasoningTokens: null, reasoningKnownRuns: 0, ...extra })
const report = (extra = {}) => ({ generatedAt: '2026-12-24T00:00:00Z', from: '2026-11-25', to: '2026-12-24', timeZone: 'UTC', kind: null, providerId: null, modelVersion: null, total: stats(), groups: [], models: [],
  unattributedRuns: 0, priceStatus: 'NOT_CONFIGURED', costs: [], unpriced: {}, reviews: [], ...extra })
const busy = stats({ runs: 4, succeeded: 2, failed: 1, unfinished: 1, successRatePercent: 66.7, failures: { MODEL_TIMEOUT: 1 }, executionP95Millis: 1500, executionSamples: 3, queueP95Millis: 20, queueSamples: 4,
  reportedRuns: 2, notReportedRuns: 1, inputTokens: 100, outputTokens: 20, totalTokens: 120 })
const full = report({ total: busy, groups: [{ kind: 'SUMMARY', providerId: 'local', modelVersion: 'model-a', statistics: busy }], models: [{ providerId: 'local', modelVersion: 'model-a' }], unattributedRuns: 2, priceStatus: 'AVAILABLE',
  costs: [{ providerId: 'local', modelVersion: 'model-a', priceVersion: 'v1', currency: 'CNY', runs: 1, amount: '0.0012' }, { providerId: 'local', modelVersion: 'model-a', priceVersion: 'v1', currency: 'USD', runs: 1, amount: '0.0100' }],
  unpriced: { USAGE_NOT_REPORTED: 1 }, reviews: [{ kind: 'SUMMARY', reviewed: 3, adopted: 2, dismissed: 1, awaitingReview: 1, adoptionRatePercent: 66.7, comparedRuns: 2, modifiedRuns: 1, modificationRatePercent: 50, confirmedFields: 0, unchangedFields: 0, fieldAgreementPercent: null }] })
const evaluation = (extra = {}) => ({ status: 'EVIDENCE_ONLY', case_count: 2, enterprise_case_count: 0, metrics: { field_accuracy: 0.75, risk_false_negative_rate: null }, counts: { matched_fields: 3, labelled_fields: 4, risk_false_negative: 0, risk_true_positive: 0 }, ...extra })

function panel(handler) {
  const host = renderHost(), requests = []
  api.agentInsights = async (filter, signal) => { requests.push({ filter, signal }); return handler(requests.length) }
  const props = reactive({ scopeKey: 'demo:admin', refreshVersion: 0 })
  host.mount({ setup: () => () => h(AgentInsights, props) })
  const check = async () => { nodes(host.root).find(node => node.tag === 'form').props.onSubmit({ preventDefault() {}, stopPropagation() {} }); await settle() }
  return Object.assign(host, { props, requests, check, done() { host.close(); Object.assign(api, original) } })
}

test('页面覆盖服务端全部未计价原因，每种失败都有下一步说明', () => {
  const source = readFileSync(new URL('../../agentflow-domain/src/main/java/io/agentflow/agent/AgentPricebook.java', import.meta.url), 'utf8')
  assert.deepEqual(source.match(/enum Unpriced \{([^}]+)\}/)[1].split(',').map(value => value.trim()).sort(), Object.keys(unpricedReasons).sort())
  assert.deepEqual(Object.keys(usageOutcomes).filter(value => !['IN_PROGRESS', 'SUCCEEDED'].includes(value)).sort(), Object.keys(usageAdvice).sort())
})

test('样本数与比例对不上时整份拒绝，不把缺失当成零', () => {
  assert.equal(readAgentInsights(full), full)
  for (const total of [stats({ runs: 1 }), { ...busy, successRatePercent: null }, stats({ successRatePercent: 0 }), stats({ totalTokens: 0 }), { ...busy, notReportedRuns: 0 }]) assert.throws(() => readAgentInsights(report({ total })), /格式/)
  for (const extra of [{ priceStatus: 'toString' }, { timeZone: 'CST' }, { costs: [{ ...full.costs[0], amount: 0.1 }] }, { groups: [{ ...full.groups[0], kind: 'NEW' }] }]) assert.throws(() => readAgentInsights(report(extra)), /格式/)
})

test('手动统计后显示分母、失败原因、分币种成本和人工复核', async () => {
  const view = panel(() => full)
  try {
    await settle(); assert.equal(view.requests.length, 0)
    await view.check()
    const shown = text(view.root)
    for (const value of ['66.7%', '成功 2，失败 1', '未完成 1', '1.5 秒', '3 个样本', '模型超时 1 次', 'CNY 0.0012', 'USD 0.0100', '服务商没有返回用量 1 次', '不等于字段准确率']) assert.ok(shown.includes(value), value)
    assert.ok(shown.includes('推理 未知'))
  } finally { view.done() }
})

test('没有运行时说明为空，价格文件有误时明确提示', async () => {
  let value = report(); const view = panel(() => value)
  try {
    await view.check(); assert.match(text(view.root), /没有符合条件的运行/); assert.doesNotMatch(text(view.root), /成功率/)
    value = report({ total: stats({ runs: 1, unfinished: 1 }), priceStatus: 'INVALID' })
    await view.check(); assert.match(text(view.root), /价格文件无法读取/); assert.match(text(view.root), /成功率.*未知/)
  } finally { view.done() }
})

test('切换账号后旧结果失效，失败时不保留旧数字', async () => {
  let release; const view = panel(count => count === 1 ? new Promise(resolve => { release = resolve }) : Promise.reject({ code: 'AGENT_INSIGHTS_RANGE_TOO_LARGE', message: 'x' }))
  try {
    await view.check(); view.props.scopeKey = 'other:admin'; await settle()
    assert.equal(view.requests[0].signal.aborted, true)
    release(full); await settle(); assert.doesNotMatch(text(view.root), /66\.7%/)
    await view.check(); assert.match(text(view.root), /缩小范围或只选一种用途/)
  } finally { view.done() }
})

test('评测报告按样本数复算，合成样本不能显示为通过', () => {
  const value = readAgentEvaluation(JSON.stringify(evaluation()))
  assert.deepEqual([value.status, value.fieldAccuracy, value.labelledFields, value.riskMissRate, value.labelledRisks], ['EVIDENCE_ONLY', 75, 4, null, 0])
  assert.equal(readAgentEvaluation(JSON.stringify(evaluation({ status: 'PASSED' }))).status, 'EVIDENCE_ONLY')
  assert.equal(readAgentEvaluation(JSON.stringify(evaluation({ status: 'PASSED', enterprise_case_count: 2 }))).status, 'PASSED')
  for (const input of ['x', '{}', JSON.stringify(evaluation({ metrics: { field_accuracy: 0.99, risk_false_negative_rate: null } })), JSON.stringify(evaluation({ metrics: { field_accuracy: 0.75, risk_false_negative_rate: 0 } }))]) assert.throws(() => readAgentEvaluation(input), /评测报告/)
})

test('选择评测文件只在本机读取，不发请求', async () => {
  const view = panel(() => full)
  try {
    const input = nodes(view.root).find(node => node.tag === 'input' && node.props.type === 'file'), content = JSON.stringify(evaluation())
    await input.props.onChange({ target: { files: [{ size: content.length, text: async () => content }], value: 'x' } }); await settle()
    assert.match(text(view.root), /EVIDENCE_ONLY/); assert.match(text(view.root), /不代表模型可以上线/); assert.match(text(view.root), /75\.0%.*4 个标注字段/)
    assert.equal(view.requests.length, 0)
    await input.props.onChange({ target: { files: [{ size: 1, text: async () => 'x' }], value: 'x' } }); await settle()
    assert.match(text(view.root), /不是有效的评测报告/); assert.doesNotMatch(text(view.root), /EVIDENCE_ONLY/)
  } finally { view.done() }
})
