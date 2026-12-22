import test from 'node:test'
import assert from 'node:assert/strict'
import { createRenderer, reactive, nextTick } from 'vue'
const { default: UrgePanel } = await import(process.env.AGENTFLOW_TEST_URGEPANELPANEL)
const { default: DraftDeletionPanel } = await import(process.env.AGENTFLOW_TEST_DRAFTDELETIONPANELPANEL)
const { api } = await import(process.env.AGENTFLOW_TEST_API)
const originalApi = { ...api }
const renderer = createRenderer({ createComment: () => ({}), insert() {}, remove() {}, parentNode: () => null, nextSibling: () => null })
function mount(Panel, listeners = {}) {
  const props = reactive({ applicationId: 'application', businessNo: 'NO-1', version: 2, disabled: false }), busy = []
  const app = renderer.createApp({ ...Panel, setup: (_, context) => Panel.setup(props, context), render: () => null }, { ...props, ...listeners, onBusy: value => busy.push(value) })
  const instance = app.mount({})
  return { props, busy, state: instance.$.setupState, close() { app.unmount(); Object.assign(api, originalApi) } }
}

test('催办发送去除空白的留言，成功后显示人数与下次可用时间', async () => {
  const sent = []
  api.urgeApplication = async (...args) => { sent.push(args); return { applicationId: 'application', roundNo: 1, recipients: 2, nextAllowedAt: '2026-12-22T02:00:00Z' } }
  const p = mount(UrgePanel)
  try {
    await p.state.open(); p.state.comment = '  请尽快处理 '; await p.state.send()
    p.state.comment = '   '; await p.state.send()
    assert.deepEqual(sent, [['application', { comment: '请尽快处理' }], ['application', { comment: undefined }]])
    assert.equal(p.state.opened, false); assert.equal(p.state.receipt.recipients, 2); assert.notEqual(p.state.nextTime, '')
    assert.deepEqual(p.busy, [true, false, true, false])
    p.props.version = 3; await nextTick(); assert.equal(p.state.receipt, null)
  } finally { p.close() }
})

test('催办过早被拒绝时保留留言并说明原因，页面忙碌时不发送', async () => {
  let calls = 0
  api.urgeApplication = async () => { calls++; throw { status: 429, code: 'URGE_TOO_FREQUENT', message: '刚刚已经提醒过处理人，请稍后再催办。' } }
  const p = mount(UrgePanel)
  try {
    await p.state.open(); p.state.comment = '留言'; await p.state.send()
    assert.match(p.state.error, /稍后再催办/); assert.equal(p.state.comment, '留言'); assert.equal(p.state.opened, true)
    p.props.disabled = true; await p.state.send(); assert.equal(calls, 1)
  } finally { p.close() }
})

test('删除草稿使用页面看到的版本，只有成功才通知关闭', async () => {
  const sent = [], deleted = []
  const p = mount(DraftDeletionPanel, { onDeleted: () => deleted.push(true) })
  try {
    api.deleteDraft = async () => { throw { status: 409, code: 'CONCURRENCY_CONFLICT', message: '内容已被其他操作更新' } }
    p.state.confirming = true; await p.state.remove()
    assert.match(p.state.error, /已被其他操作更新/); assert.equal(deleted.length, 0); assert.equal(p.state.confirming, true)
    api.deleteDraft = async (...args) => { sent.push(args); return { applicationId: 'application', businessNo: 'NO-1' } }
    await p.state.remove()
    assert.deepEqual(sent, [['application', { expectedVersion: 2 }]]); assert.equal(deleted.length, 1); assert.deepEqual(p.busy, [true, false, true, false])
  } finally { p.close() }
})
