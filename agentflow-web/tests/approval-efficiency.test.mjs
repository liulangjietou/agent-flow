import test from 'node:test'
import assert from 'node:assert/strict'
import { h, reactive } from 'vue'
import { nodes, renderHost, settle, text } from './render-host.mjs'

const { api } = await import(process.env.AGENTFLOW_TEST_API)
const { readApprovalEfficiency, readWaitingPage } = await import(process.env.AGENTFLOW_TEST_API.replace(/api\.js$/, 'approvalEfficiency.js'))
const { default: ApprovalEfficiency } = await import(process.env.AGENTFLOW_TEST_APPROVALEFFICIENCYRENDERED)
const original = { ...api }
const span = (extra = {}) => ({ rounds: 0, samples: 0, returned: 0, rejected: 0, terminated: 0, inApproval: 0, invalidTiming: 0, ...extra })
const some = span({ rounds: 5, samples: 2, p50Seconds: 600, p90Seconds: 7200, returned: 1, terminated: 1, inApproval: 1 })
const node = { processKey: 'expense', definitionVersion: 2, nodeId: 'review', nodeName: '财务会签', visits: 6, applications: 4, repeatVisits: 2, samples: 3, p50Seconds: 480, p90Seconds: 1200, unfinished: 1, terminated: 1, unrecorded: 1, invalidTiming: 0 }
const waiting = { processKey: 'expense', definitionVersion: 2, nodeId: 'review', nodeName: '财务会签', approvals: 2, tasks: 3, p50Seconds: 600, p90Seconds: 90000, oldestStartedAt: '2026-12-22T00:00:00Z', oldestSeconds: 90000 }
const empty = { generatedAt: '2026-12-24T00:00:00Z', from: '2026-11-25', to: '2026-12-24', timeZone: 'UTC', processKey: '', organization: '总部', total: span(), versions: [], moreVersions: false, organizations: [], moreOrganizations: false,
  roundNumbers: [], nodes: [], moreNodes: false, unverifiedRounds: 0, unrecordedHistoricalRounds: 0, backlog: { approvals: 0, tasks: 0, pausedApprovals: 0, nodes: [], moreNodes: false } }
const full = { ...empty, total: some, versions: [{ processKey: 'expense', definitionVersion: 2, span: some }], organizations: [{ legalEntityName: '总部', departmentName: '研发部', span: some }, { span: span({ rounds: 1, inApproval: 1 }) }],
  roundNumbers: [{ roundNo: 1, andAbove: false, span: some }, { roundNo: 3, andAbove: true, span: some }], nodes: [node], unverifiedRounds: 1, unrecordedHistoricalRounds: 4, backlog: { approvals: 2, tasks: 3, pausedApprovals: 1, nodes: [waiting], moreNodes: false } }
const item = (id, extra = {}) => ({ applicationId: id, businessNo: 'NO-' + id, title: '差旅 ' + id, roundNo: 1, startedAt: '2026-12-22T00:00:00Z', waitingSeconds: 90000, openTasks: 1, ...extra })
const page = (items, more = false) => ({ generatedAt: '2026-12-24T00:00:00Z', items, more })

function panel(report, list = async () => page([])) {
  const host = renderHost(), requests = [], details = [], opened = []
  api.approvalEfficiency = async (filter, signal) => { requests.push({ filter, signal }); return report(requests.length) }
  api.approvalWaiting = async (filter, signal) => { details.push({ filter, signal }); return list(details.length) }
  const props = reactive({ scopeKey: 'demo:admin', filter: { from: '2026-11-25', to: '2026-12-24', organization: '总部' } })
  host.mount({ setup: () => () => h(ApprovalEfficiency, { ...props, onOpen: id => opened.push(id) }) })
  const click = async label => { const button = nodes(host.root).find(value => value.tag === 'button' && text(value) === label); assert.ok(button, label); button.props.onClick(); await settle() }
  return Object.assign(host, { props, requests, details, opened, click, done() { host.close(); Object.assign(api, original) } })
}

test('合计、样本与分位数对不上时整份拒绝', () => {
  assert.equal(readApprovalEfficiency(full), full); assert.equal(readApprovalEfficiency(empty), empty)
  for (const extra of [{ total: { ...some, rounds: 9 } }, { total: span({ p50Seconds: 0 }) }, { total: { ...some, p90Seconds: 1 } }, { total: { ...some, p50Seconds: undefined } }, { nodes: [{ ...node, visits: 7 }] },
    { nodes: [{ ...node, repeatVisits: 1 }] }, { backlog: { ...full.backlog, nodes: [{ ...waiting, oldestStartedAt: 'x' }] } }, { timeZone: 'CST' }]) assert.throws(() => readApprovalEfficiency({ ...full, ...extra }), /格式/)
  assert.throws(() => readWaitingPage(page([item('a', { startedAt: '' })])), /格式/); assert.throws(() => readWaitingPage({ items: [] }), /格式/)
})

test('显示统计时间、样本量、未计入数量，积压与完成耗时分开', async () => {
  const view = panel(() => full)
  try {
    await settle(); let shown = text(view.root)
    for (const value of ['统计于', '其中 2 轮已批准', '退回 1，撤回或终止 1，在审 1', '有 1 轮对不上流程历史', '有 4 个历史轮次', '含重新办理 2 次', '未完成 1，中途终止 1，缺少办理记录 1', '2 处节点审批正在等待，共 3 项待办', '另有 1 处已暂停', '1 天 1 小时']) assert.ok(shown.includes(value), value)
    await view.click('提交时组织'); shown = text(view.root)
    assert.match(shown, /总部 \/ 研发部/); assert.match(shown, /提交时未记录组织.*—/)
    await view.click('第几轮提交'); assert.match(text(view.root), /第 3 轮及以后/)
    assert.equal(view.requests.length, 1)
  } finally { view.done() }
})

test('没有数据时说明为空，不显示零时长', async () => {
  const view = panel(() => empty)
  try { await settle(); const shown = text(view.root); assert.match(shown, /没有提交轮次/); assert.match(shown, /没有可核对的节点记录/); assert.doesNotMatch(shown, /0 秒/) } finally { view.done() }
})

test('打开节点明细并续页，续页失败保留已读内容后重试', async () => {
  const view = panel(() => full, async count => { if (count === 1) return page([item('a'), item('b')], true); if (count === 2) throw { message: '服务不可用' }; return page([item('b'), item('c')]) })
  try {
    await settle(); await view.click('查看申请')
    assert.deepEqual(view.details[0].filter, { processKey: 'expense', definitionVersion: 2, nodeId: 'review', organization: '总部' })
    await view.click('继续读取'); assert.match(text(view.root), /服务不可用/); assert.match(text(view.root), /差旅 a/)
    await view.click('重试')
    assert.deepEqual([view.details[2].filter.afterId, view.details[2].filter.afterStartedAt], ['b', '2026-12-22T00:00:00Z'])
    assert.equal(text(view.root).split('差旅 b').length, 2); assert.match(text(view.root), /差旅 c/)
    const open = nodes(view.root).filter(value => value.tag === 'button' && text(value) === '查看申请'); open.at(-1).props.onClick(); assert.deepEqual(view.opened, ['c'])
    await view.click('收起'); assert.doesNotMatch(text(view.root), /差旅/)
  } finally { view.done() }
})

test('条件或账号改变后旧统计与旧明细都失效，失败可重试', async () => {
  let release; const view = panel(count => { if (count === 3) throw { message: '统计失败' }; return full }, () => new Promise(resolve => { release = resolve }))
  try {
    await settle(); await view.click('查看申请')
    view.props.filter = { from: '2026-12-01', to: '2026-12-24' }; await settle()
    assert.equal(view.details[0].signal.aborted, true); release(page([item('old')])); await settle(); assert.doesNotMatch(text(view.root), /差旅 old/)
    view.props.scopeKey = 'other:admin'; await settle(); assert.match(text(view.root), /统计失败/); assert.doesNotMatch(text(view.root), /财务会签/)
    await view.click('重试'); assert.match(text(view.root), /财务会签/)
    view.props.scopeKey = ''; await settle(); assert.equal(view.requests.length, 4); assert.doesNotMatch(text(view.root), /财务会签/)
  } finally { view.done() }
})
