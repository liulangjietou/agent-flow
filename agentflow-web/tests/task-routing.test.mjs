import test from 'node:test'
import assert from 'node:assert/strict'
import { createRenderer, reactive } from 'vue'
const { default: Panel } = await import(process.env.AGENTFLOW_TEST_TASKROUTINGPANEL)
const { api } = await import(process.env.AGENTFLOW_TEST_API)
const rules = await import(process.env.AGENTFLOW_TEST_TASK_ROUTING)
const originalApi = { ...api }
const settle = () => new Promise(resolve => setImmediate(resolve))
const renderer = createRenderer({ createComment: () => ({}), insert() {}, remove() {}, parentNode: () => null, nextSibling: () => null })
const options = () => ({ taskId: 'task', applicationVersion: 3, returnTargets: [{ nodeId: 'manager', nodeName: '主管审批' }], additionalApprovers: ['bob'] })
function mount() {
  const props = reactive({ task: { taskId: 'task', version: 3 }, scopeKey: 'demo:finance', locked: false }), sent = []
  const app = renderer.createApp({ ...Panel, setup: (_, context) => Panel.setup(props, context), render: () => null }, { ...props, onExecute: value => sent.push(value) })
  const instance = app.mount({})
  return { props, sent, state: instance.$.setupState, close() { app.unmount(); Object.assign(api, originalApi) } }
}

test('退回必须选择节点并写明原因，追加审批人的意见选填', async () => {
  api.taskRouting = async () => options()
  const p = mount()
  try {
    await settle(); assert.equal(p.state.mode, 'return')
    p.state.node = 'manager'; p.state.execute(); assert.equal(p.sent.length, 0)
    p.state.comment = ' 金额有误 '; p.state.execute()
    assert.deepEqual(p.sent[0], { kind: 'return', label: '主管审批', input: { targetNodeId: 'manager', comment: '金额有误', expectedVersion: 3 } })
    p.state.mode = 'append'; p.state.comment = ''; p.state.user = 'bob'; p.state.execute()
    assert.deepEqual(p.sent[1], { kind: 'append', label: 'bob', input: { targetUser: 'bob', comment: undefined, expectedVersion: 3 } })
    p.props.locked = true; p.state.execute(); assert.equal(p.sent.length, 2)
  } finally { p.close() }
})

test('申请版本已变化或没有可用选项时不能提交，任务变化后重新读取', async () => {
  api.taskRouting = async () => ({ ...options(), applicationVersion: 4 })
  const p = mount()
  try {
    await settle(); assert.equal(p.state.stale, true)
    p.state.node = 'manager'; p.state.comment = '原因'; p.state.execute(); assert.equal(p.sent.length, 0)
    api.taskRouting = async () => ({ ...options(), applicationVersion: 5, returnTargets: [], additionalApprovers: [] })
    p.props.task = { taskId: 'task', version: 5 }; await settle()
    assert.equal(p.state.available, false); assert.equal(p.state.comment, '')
  } finally { p.close() }
})

test('选项和回执必须与当前任务及原命令一致', () => {
  assert.equal(rules.readTaskRouting(options(), 'task').returnTargets.length, 1)
  assert.throws(() => rules.readTaskRouting(options(), 'other'))
  assert.throws(() => rules.readTaskRouting({ ...options(), additionalApprovers: ['bob', 'bob'] }, 'task'))
  const input = { targetNodeId: 'manager', comment: '原因', expectedVersion: 3 }
  const receipt = { taskId: 'task', applicationId: 'a', applicationVersion: 4, action: 'RETURN_TO_NODE', targetNodeId: 'manager', auditEventId: 'e' }
  rules.validateTaskRoutingReceipt(receipt, 'task', 'RETURN_TO_NODE', input)
  assert.throws(() => rules.validateTaskRoutingReceipt({ ...receipt, applicationVersion: 5 }, 'task', 'RETURN_TO_NODE', input))
  assert.throws(() => rules.validateTaskRoutingReceipt({ ...receipt, targetNodeId: 'other' }, 'task', 'RETURN_TO_NODE', input))
})
