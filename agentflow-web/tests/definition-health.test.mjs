import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { h, reactive } from 'vue'
import { nodes, renderHost, settle, text } from './render-host.mjs'

const { healthFindings, healthText } = await import(process.env.AGENTFLOW_TEST_API.replace(/api\.js$/, 'definitionHealth.js'))
const { default: DefinitionHealth } = await import(process.env.AGENTFLOW_TEST_DEFINITIONHEALTHRENDERED)
const graph = { nodes: [{ id: 'gate', name: '金额判断', type: 'EXCLUSIVE_GATEWAY', properties: {} }, { id: 'review', name: '财务审批', type: 'USER_TASK', properties: {} }, { id: 'end', name: '结束', type: 'END', properties: {} }],
  edges: [{ id: 'large', source: 'gate', target: 'review', condition: 'amount > 1000' }, { id: 'other', source: 'gate', target: 'end', condition: '', defaultBranch: true }] }
const formSchema = { schemaVersion: 3, fields: [{ key: 'amount', label: '报销金额', type: 'NUMBER', required: true }] }
const finding = (level, rule, extra = {}) => ({ level, rule, targetId: null, fieldKey: null, relatedIds: [], sampleValue: null, missingValue: false, detail: null, ...extra })

function view(props) {
  const host = renderHost(), events = [], state = reactive({ graph, formSchema, locatable: true, ...props, onLocate: id => events.push('node:' + id), onField: key => events.push('field:' + key) })
  host.mount({ setup: () => () => h(DefinitionHealth, state) })
  return Object.assign(host, { events, state })
}

test('服务端新增的每条规则都有原因和建议，未收录的规则保留编号', () => {
  const source = readFileSync(new URL('../../agentflow-domain/src/main/java/io/agentflow/definition/DefinitionHealthCheck.java', import.meta.url), 'utf8')
  const rules = [...new Set([...source.matchAll(/Finding\.of\(Level\.(?:WARNING|UNVERIFIED), "([A-Z_]+)"/g)].map(match => match[1]))]
  assert.equal(rules.length, 9)
  for (const rule of [...rules, 'BRANCH_COVERAGE_GAP', 'BRANCH_OVERLAP', 'BRANCH_COVERAGE_UNPROVEN']) {
    const { reason, advice } = healthText(finding('WARNING', rule)); assert.doesNotMatch(reason, new RegExp(rule)); assert.ok(reason && advice)
  }
  assert.match(healthText(finding('BLOCKING', 'FUTURE_RULE', { targetId: 'review' })).reason, /FUTURE_RULE/)
  assert.match(healthText(finding('BLOCKING', 'INVALID_CONDITION_AT', { targetId: 'large', detail: '7' })).reason, /第 7 个字符/)
  assert.match(healthText(finding('BLOCKING', 'RISK_FIELD_RESTRICTED', { detail: 'risk:r1' })).reason, /风险规则 r1/)
  assert.match(healthText(finding('BLOCKING', 'FIELD_EDIT_UNSUPPORTED', { targetId: 'review', fieldKey: 'amount' })).reason, /字段不能授权/)
})

test('旧服务没有体检字段时仍完整显示阻断原因，覆盖缺口不重复', () => {
  const items = healthFindings({ errors: ['ASSIGNEE_NOT_AVAILABLE:review', 'BRANCH_COVERAGE_GAP:gate', 'END_REQUIRED'], branchDiagnostics: [{ severity: 'ERROR', code: 'BRANCH_COVERAGE_GAP', gatewayId: 'gate', field: 'amount', edgeIds: [], sampleValue: '1000', missingValue: false }] })
  assert.deepEqual(items.map(item => [item.level, item.rule, item.targetId]), [['BLOCKING', 'ASSIGNEE_NOT_AVAILABLE', 'review'], ['BLOCKING', 'END_REQUIRED', null], ['BLOCKING', 'BRANCH_COVERAGE_GAP', 'gate']])
  assert.deepEqual(healthFindings(null), []); assert.deepEqual(healthFindings({ errors: ['X'], branchDiagnostics: [], findings: [] }), [])
})

test('按阻断、警告、待验证分组，显示触发示例并定位到节点、连线和字段', async () => {
  const host = view({ findings: [finding('UNVERIFIED', 'BRANCH_SAMPLE_REQUIRED', { targetId: 'gate', relatedIds: ['amount'] }), finding('WARNING', 'BRANCH_OVERLAP', { targetId: 'gate', fieldKey: 'amount', relatedIds: ['large'], sampleValue: '2000' }),
    finding('BLOCKING', 'INVALID_CONDITION', { targetId: 'large' })] })
  try {
    await settle(); const content = text(host.root)
    assert.ok(content.indexOf('阻断发布') < content.indexOf('警告') && content.indexOf('警告') < content.indexOf('待验证'))
    assert.match(content, /触发示例：报销金额 = 2000/); assert.match(content, /相关：→ 财务审批/); assert.match(content, /相关：报销金额/); assert.match(content, /建议：/)
    await host.press(host.button('定位连线')); await host.press(host.button('定位节点')); await host.press(host.button('定位字段'))
    assert.deepEqual(host.events, ['node:large', 'node:gate', 'field:amount'])
  } finally { host.close() }
})

test('边界值逐个显示实际进入的分支；发布确认中只读展示，不出现定位按钮', async () => {
  const samples = [['999', 'other'], ['1000', 'other'], ['1001', 'large']].map(([value, edgeId]) => ({ gatewayId: 'gate', field: 'amount', value, missingValue: false, edgeId }))
  const host = view({ findings: [finding('WARNING', 'CONDITION_FIELD_MAY_BE_MISSING', { targetId: 'gate', fieldKey: 'amount' })], samples: [...samples, { gatewayId: 'gate', field: 'amount', missingValue: true, edgeId: null }], locatable: false })
  try {
    await settle()
    assert.deepEqual(nodes(host.root).filter(node => node.tag === 'tr').map(text), ['报销金额进入', '999→ 结束', '1000→ 结束', '1001→ 财务审批', '未填写没有分支'])
    assert.equal(nodes(host.root).filter(node => node.tag === 'button').length, 0)
  } finally { host.close() }
})
