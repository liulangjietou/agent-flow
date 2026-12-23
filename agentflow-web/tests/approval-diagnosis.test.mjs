import test from 'node:test'
import assert from 'node:assert/strict'
import { h, reactive } from 'vue'
import { nodes, renderHost, settle, text } from './render-host.mjs'

const { api } = await import(process.env.AGENTFLOW_TEST_API)
const { ApprovalDiagnosisQuery, diagnosisFilter, diagnosisReason, readDiagnosisPage } = await import(process.env.AGENTFLOW_TEST_API.replace(/api\.js$/, 'approvalDiagnosis.js'))
const { default: ApprovalDiagnoses } = await import(process.env.AGENTFLOW_TEST_APPROVALDIAGNOSESRENDERED)
const originalApi = { ...api }
const item = (id, overrides = {}) => ({ key: id + ':t', kind: 'NO_APPROVER', reason: 'ASSIGNEE_INELIGIBLE', applicationId: id, businessNo: 'NO-' + id, title: '采购申请 ' + id, processKey: 'buy', definitionVersion: 1, roundNo: 1,
  nodeId: 'review', nodeName: '财务审批', taskId: 't', assignee: 'cashier', approvers: [], approverCount: 0, since: '2026-12-22T00:00:00Z', actions: ['REASSIGN'], ...overrides })
const page = (items, overrides = {}) => ({ observedAt: '2026-12-23T00:00:00Z', items, scannedApplications: items.length, ...overrides })

function panel(handler) {
  const host = renderHost(), requests = [], opened = []
  api.approvalDiagnoses = async (filter, signal) => { requests.push({ filter, signal }); return handler(filter, requests.length) }
  const props = reactive({ scopeKey: 'demo:admin', refreshVersion: 0, onOpen: id => opened.push(id) })
  host.mount({ setup: () => () => h(ApprovalDiagnoses, props) })
  return Object.assign(host, { props, requests, opened, done() { host.close(); Object.assign(api, originalApi) } })
}

test('筛选只提交已填写的条件，版本必须依附流程', () => {
  assert.deepEqual(diagnosisFilter('', '', '', '', ''), {})
  assert.deepEqual(diagnosisFilter('OVERDUE', ' buy ', '2', '2026-12-01', '2026-12-02'), { kind: 'OVERDUE', processKey: 'buy', definitionVersion: 2, from: '2026-12-01', to: '2026-12-02' })
  for (const [key, version] of [['', '1'], ['buy', '0'], ['buy', '1.5'], ['buy', '2147483648']]) assert.throws(() => diagnosisFilter('', key, version, '', ''), /版本/)
  assert.throws(() => diagnosisFilter('', '', '', '2026-12-03', '2026-12-02'), /开始日期/)
})

test('格式不完整的响应按读取失败处理，未知原因保留代码', () => {
  for (const value of [null, {}, { items: [] }, page([{ ...item('a'), kind: 'NEW' }]), page([{ ...item('a'), approvers: null }])]) assert.throws(() => readDiagnosisPage(value), /格式/)
  assert.match(diagnosisReason('FUTURE_REASON'), /FUTURE_REASON/)
})

test('继续检查按位置追加并去重，失败时保留结果和位置，重复点击只发一次', async () => {
  let fail = false, calls = 0
  const query = new ApprovalDiagnosisQuery(async filter => { calls++; if (fail) throw { message: '服务不可用' }
    return filter.cursor ? page([item('b'), item('c')], { scannedApplications: 3 }) : page([item('a'), item('b')], { scannedApplications: 500, nextCursor: 'next' }) })
  await query.load('demo:admin', {})
  fail = true; await query.more()
  assert.equal(query.error, '服务不可用'); assert.equal(query.items.length, 2); assert.equal(query.nextCursor, 'next')
  fail = false; calls = 0; await Promise.all([query.more(), query.more()])
  assert.equal(calls, 1); assert.deepEqual(query.items.map(value => value.applicationId), ['a', 'b', 'c']); assert.equal(query.scanned, 503); assert.equal(query.nextCursor, '')
  await query.more(); assert.equal(calls, 1)
})

test('切换账号后，旧账号的迟到结果不能显示', async () => {
  const requests = [], query = new ApprovalDiagnosisQuery((filter, signal) => new Promise(resolve => requests.push({ resolve, signal })))
  const first = query.load('demo:admin', {}), second = query.load('other:admin', {})
  assert.equal(requests[0].signal.aborted, true)
  requests[1].resolve(page([item('b')])); await second
  requests[0].resolve(page([item('a')])); await first
  assert.deepEqual(query.items.map(value => value.applicationId), ['b'])
  await query.load('', {}); assert.equal(query.loaded, false); assert.equal(requests.length, 2)
})

test('列出原因和可用处理，进入原申请处理；处理后重新检查即移出', async () => {
  let handled = false
  const view = panel(() => handled ? page([], { scannedApplications: 1 }) : page([item('a'), item('b', { kind: 'STATE_MISMATCH', reason: 'PARENT_ENDED', nodeName: null, assignee: null, actions: [], relatedApplicationId: 'parent' })]))
  try {
    await settle()
    const content = text(view.root)
    assert.match(content, /无人可办/); assert.match(content, /财务审批：当前办理人已停用或失去审批资格/); assert.match(content, /可用处理：改派待办/); assert.match(content, /已检查 2 份在审申请/)
    // 页面自身不提供任何写操作，只能打开申请。
    assert.deepEqual(nodes(view.root).filter(node => node.tag === 'button').map(node => text(node).trim()), ['重新检查', '检查', '打开处理', '查看申请', '查看关联申请'])
    await view.press(view.button('打开处理')); await view.press(view.button('查看关联申请'))
    assert.deepEqual(view.opened, ['a', 'parent'])
    handled = true; view.props.refreshVersion++; await settle()
    assert.equal(view.requests.length, 2); assert.match(text(view.root), /没有需要处理的申请，共检查 1 份在审申请/)
  } finally { view.done() }
})

test('逾期时长按服务端核对时间计算，催办间隔未到时说明何时可用', async () => {
  const view = panel(() => page([item('a', { kind: 'OVERDUE', reason: 'TASK_OVERDUE', approvers: ['bob'], approverCount: 12, dueAt: '2026-12-22T22:30:00Z', nextUrgeAt: '2026-12-23T00:30:00Z' })]))
  try { await settle(); const content = text(view.root); assert.match(content, /已逾期 1 小时 30 分/); assert.match(content, /bob 等 12 人/); assert.match(content, /后可再次催办/) } finally { view.done() }
})

test('没查完时不能显示为全部正常，读取失败可以重试', async () => {
  const view = panel((filter, count) => { if (count === 1) throw { message: '服务暂不可用' }; return filter.cursor ? page([item('z')]) : page([], { scannedApplications: 500, nextCursor: 'next' }) })
  try {
    await settle(); assert.match(text(view.root), /服务暂不可用/); assert.doesNotMatch(text(view.root), /没有需要处理/)
    await view.press(view.button('重试'))
    assert.match(text(view.root), /已检查的 500 份申请中没有需要处理的申请，后面还有申请没有检查/)
    await view.press(view.button('继续检查'))
    assert.equal(view.requests.at(-1).filter.cursor, 'next'); assert.match(text(view.root), /采购申请 z/)
  } finally { view.done() }
})

test('修改筛选立即清除旧结果，重新检查后按新条件读取', async () => {
  const view = panel(() => page([item('a')]))
  try {
    await settle()
    const key = nodes(view.root).find(node => node.tag === 'input' && node.props.placeholder === '全部流程')
    key.value = 'buy'; key.listeners.input({ target: key }); await settle()
    assert.doesNotMatch(text(view.root), /采购申请 a/); assert.match(text(view.root), /筛选已改变/)
    nodes(view.root).find(node => node.tag === 'form').props.onSubmit({ preventDefault() {}, stopPropagation() {} }); await settle()
    assert.equal(view.requests.at(-1).filter.processKey, 'buy'); assert.match(text(view.root), /采购申请 a/)
  } finally { view.done() }
})
