import test from 'node:test'
import assert from 'node:assert/strict'
import { createRenderer, reactive } from 'vue'
const rules = await import(process.env.AGENTFLOW_TEST_TASK_REASSIGNMENT)
const { default: Panel } = await import(process.env.AGENTFLOW_TEST_TASKREASSIGNMENTPANELPANEL)
const { api, writeRequests } = await import(process.env.AGENTFLOW_TEST_API)
const originalApi = { ...api }, originalFetch = globalThis.fetch
globalThis.localStorage = { getItem: () => 'reassignment-test-token', setItem() {}, removeItem() {} }
const settle = () => new Promise(resolve => setImmediate(resolve))
const renderer = createRenderer({ createComment: () => ({}), insert() {}, remove() {}, parentNode: () => null, nextSibling: () => null })
const item = () => ({ taskId: 'task', nodeId: 'review', nodeName: '主管审批', assignee: 'manager', effectiveApprovers: [], countersign: false, reassignable: true, createdAt: '2026-12-22T01:00:00Z' })
const input = () => ({ targetUser: 'bob', reason: '原审批人已离职', expectedVersion: 3 })
const receipt = () => ({ taskId: 'task', applicationId: 'application', roundNo: 1, applicationVersion: 4, previousAssignee: 'manager', assignee: 'bob', auditEventId: 'event' })
function mount() {
  const props = reactive({ applicationId: 'application', roundNo: 1, version: 3, scopeKey: 'demo:admin', locked: false }), changed = [], busy = []
  const app = renderer.createApp({ ...Panel, setup: (_, context) => Panel.setup(props, context), render: () => null }, { ...props, onChanged: () => changed.push(true), onBusy: value => busy.push(value) })
  const instance = app.mount({})
  return { props, changed, busy, state: instance.$.setupState, close() { app.unmount(); Object.assign(api, originalApi) } }
}

test('待办清单和可选人员必须完整，目标、原因和版本不合格时不能提交', () => {
  assert.equal(rules.readReassignableTasks([item()]).length, 1)
  for (const change of [{ taskId: '' }, { effectiveApprovers: ['bob', 'bob'] }, { reassignable: undefined }, { countersign: 'no' }, { dueAt: 'tomorrow' }]) {
    assert.throws(() => rules.readReassignableTasks([{ ...item(), ...change }]), /无法核对/)
  }
  assert.throws(() => rules.readReassignableTasks([item(), item()]), /无法核对/)
  assert.throws(() => rules.readReassignmentTargets(['bob', '']), /无法核对/)
  assert.deepEqual(rules.reassignmentInput(['bob'], 'bob', ' 原审批人已离职 ', 3), input())
  assert.throws(() => rules.reassignmentInput(['bob'], 'finance', '原因', 3), /接手/)
  assert.throws(() => rules.reassignmentInput(['bob'], 'bob', ' ', 3), /原因/)
  assert.throws(() => rules.reassignmentInput(['bob'], 'bob', '原因', 0), /版本/)
})

test('面板标出无人办理的待办，确认前不写入，成功后只通知一次刷新', async () => {
  const sent = []
  api.reassignableTasks = async () => [item()]
  api.reassignmentTargets = async (...args) => { assert.deepEqual(args.slice(0, 3), ['application', 1, 'task']); return ['bob', 'finance'] }
  api.reassignTask = async (...args) => { sent.push(args); return receipt() }
  const p = mount()
  try {
    await settle(); assert.equal(p.state.stuck, 1); assert.equal(p.state.holder(item()), 'manager')
    await p.state.choose(p.state.tasks[0]); assert.deepEqual(p.state.targets, ['bob', 'finance'])
    p.state.reason = '原审批人已离职'; await p.state.execute(); assert.equal(sent.length, 0); assert.match(p.state.error, /接手/)
    p.state.target = 'bob'; await p.state.execute()
    assert.deepEqual(sent, [['application', 1, 'task', input()]]); assert.equal(p.changed.length, 1); assert.deepEqual(p.busy, [true, false])
    p.props.locked = true; await p.state.choose(p.state.tasks[0]); assert.equal(p.state.selected, null)
  } finally { p.close() }
})

test('切换申请后丢弃迟到名单，版本冲突给出刷新提示并保留填写内容', async () => {
  let release; const waiting = new Promise(resolve => { release = resolve })
  api.reassignableTasks = async id => id === 'application' ? waiting : []
  const p = mount()
  try {
    p.props.applicationId = 'other'; await settle(); release([item()]); await settle()
    assert.deepEqual(p.state.tasks, [])
    api.reassignableTasks = async () => [item()]; api.reassignmentTargets = async () => ['bob']
    api.reassignTask = async () => { throw { status: 409, code: 'CONCURRENCY_CONFLICT', message: 'conflict' } }
    p.props.applicationId = 'application'; await settle(); await p.state.choose(p.state.tasks[0])
    p.state.target = 'bob'; p.state.reason = '原因'; await p.state.execute()
    assert.match(p.state.error, /刷新申请详情/); assert.equal(p.state.reason, '原因'); assert.equal(p.changed.length, 0)
  } finally { p.close() }
})

test('损坏或错配的改派回执保留原幂等键，恢复后才清除', async () => {
  for (const change of [{ assignee: 'finance' }, { applicationVersion: 3 }, { taskId: 'other' }, { auditEventId: '' }]) {
    assert.throws(() => rules.validateReassignmentReceipt({ ...receipt(), ...change }, 'application', 1, 'task', input()), e => e.code === 'RESPONSE_UNREADABLE')
  }
  const calls = []; writeRequests.setActor({ tenantId: 'demo', userId: 'reassignment-unreadable' })
  globalThis.fetch = async (url, init) => { calls.push([url, new Headers(init.headers).get('Idempotency-Key'), init.body]); return Response.json(calls.length === 1 ? { ...receipt(), assignee: 'finance' } : receipt()) }
  try {
    await assert.rejects(api.reassignTask('application', 1, 'task', input()), e => e.code === 'RESPONSE_UNREADABLE')
    assert.equal(writeRequests.pending().length, 1)
    await writeRequests.recover(writeRequests.pending()[0].id)
    assert.equal(calls[0][1], calls[1][1]); assert.equal(calls[0][2], calls[1][2]); assert.match(calls[0][0], /\/runtime\/tasks\/task\/reassign$/)
    assert.equal(writeRequests.pending().length, 0)
  } finally { globalThis.fetch = originalFetch }
})
