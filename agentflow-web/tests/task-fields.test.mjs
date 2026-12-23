import test from 'node:test'
import assert from 'node:assert/strict'
import { createRenderer, reactive } from 'vue'
const rules = await import(process.env.AGENTFLOW_TEST_TASK_FIELDS)
const forms = await import(process.env.AGENTFLOW_TEST_FORM_SCHEMA_RULES)
const { api } = await import(process.env.AGENTFLOW_TEST_API)
const { default: Panel } = await import(process.env.AGENTFLOW_TEST_TASKFIELDSPANEL)
const { default: Changes } = await import(process.env.AGENTFLOW_TEST_FIELDCHANGESPANEL)
const originalApi = { ...api }
const settle = () => new Promise(resolve => setImmediate(resolve))
const renderer = createRenderer({ createComment: () => ({}), insert() {}, remove() {}, parentNode: () => null, nextSibling: () => null })
function mount(component, initial, handlers = {}) {
  const props = reactive(initial)
  const app = renderer.createApp({ ...component, setup: (_, context) => component.setup(props, context), render: () => null }, { ...props, ...handlers })
  const instance = app.mount({})
  return { props, state: instance.$.setupState, close() { app.unmount(); Object.assign(api, originalApi) } }
}
const number = (key, extra = {}) => ({ key, label: key, type: 'NUMBER', required: false, ...extra })
const editable = (version = 3) => ({ taskId: 'task', applicationVersion: version, formSchema: { schemaVersion: 3, fields: [number('approved'), number('fee')] }, values: { approved: '10' } })
const panel = (handlers = {}) => mount(Panel, { task: { taskId: 'task', version: 3 }, scopeKey: 'demo:finance', locked: false, serverErrors: {} }, handlers)

test('只提交改动的字段，清空用 null，未改动或填写错误时不提交', async () => {
  api.taskFields = async () => editable()
  const sent = [], dirty = [], p = panel({ onSave: value => sent.push(value), onDirty: value => dirty.push(value) })
  try {
    await settle(); p.state.save(); assert.equal(sent.length, 0)
    p.state.values = { approved: '', fee: '5' }; await settle(); assert.deepEqual(dirty, [true])
    p.state.save(); assert.deepEqual(sent, [{ expectedVersion: 3, values: { approved: null, fee: '5' } }])
    p.state.values = { approved: 'abc' }; p.state.save(); assert.equal(sent.length, 1); assert.equal(p.state.errors.approved, 'INVALID_NUMBER')
    p.state.reset(); await settle(); assert.equal(p.state.dirty, false); assert.equal(dirty.at(-1), false)
    p.state.values = { approved: '11' }; p.props.locked = true; p.state.save(); assert.equal(sent.length, 1)
  } finally { p.close() }
  assert.equal(dirty.at(-1), false)
})

const wait = () => new Promise(resolve => setTimeout(resolve, 340))
const reason = { key: 'reason', label: '说明', type: 'TEXT', required: true }
const conditional = (fields, values = { approved: '5' }) => ({ taskId: 'task', applicationVersion: 3, conditional: true, formSchema: { schemaVersion: 3, fields }, values })

test('修改后才适用的必填字段出现并填写后一次保存，变回不适用时不提交', async () => {
  api.taskFields = async () => conditional([number('approved')])
  const calls = []
  api.previewTaskFields = async (taskId, input) => { calls.push({ taskId, input }); return conditional(Number(input.values.approved) > 10 ? [number('approved'), reason] : [number('approved')], input.values) }
  const sent = [], p = panel({ onSave: value => sent.push(value) })
  try {
    await settle(); p.state.edit({ approved: '1' }); p.state.edit({ approved: '20' })
    p.state.save(); assert.equal(sent.length, 0)
    await wait(); assert.deepEqual(calls, [{ taskId: 'task', input: { expectedVersion: 3, values: { approved: '20' } } }])
    p.state.save(); assert.equal(sent.length, 0); assert.equal(p.state.errors.reason, 'REQUIRED')
    p.state.edit({ approved: '20', reason: '合同调整' }); await wait(); p.state.save()
    assert.deepEqual(sent, [{ expectedVersion: 3, values: { approved: '20', reason: '合同调整' } }])
    p.state.edit({ approved: '8', reason: '合同调整' }); await wait(); await wait(); p.state.save()
    assert.deepEqual(sent.at(-1), { expectedVersion: 3, values: { approved: '8' } }); assert.equal('reason' in p.state.shown, false)
    p.state.edit({ approved: '30' }); await wait(); await wait(); assert.equal(p.state.shown.reason, '合同调整')
    p.state.reset(); await settle(); assert.equal(p.state.dirty, false); assert.equal(p.state.schema.fields.length, 1)
  } finally { p.close() }
})

test('链式条件逐级展开，不再适用的原内容会提示清除', async () => {
  const detail = { key: 'detail', label: '明细', type: 'TEXT', required: true }
  api.taskFields = async () => conditional([number('approved'), reason, detail], { approved: '20', reason: '原因', detail: '明细' })
  api.previewTaskFields = async (_, { values }) => {
    const large = Number(values.approved ?? '20') > 10, explained = large && ('reason' in values ? values.reason : '原因')
    return conditional([number('approved'), ...(large ? [reason] : []), ...(explained ? [detail] : [])], values)
  }
  const sent = [], p = panel({ onSave: value => sent.push(value) })
  try {
    await settle(); p.state.edit({ approved: '5', reason: '原因', detail: '明细' }); await wait(); await wait()
    assert.deepEqual(p.state.cleared.map(field => field.key), ['reason', 'detail'])
    p.state.save(); assert.deepEqual(sent, [{ expectedVersion: 3, values: { approved: '5' } }])
    p.state.edit({ approved: '30' }); await wait(); await wait(); await wait()
    assert.deepEqual(p.state.schema.fields.map(field => field.key), ['approved', 'reason', 'detail']); assert.deepEqual(p.state.cleared, [])
  } finally { p.close() }
})

test('核对失败时保留输入并可重试，迟到的结果不覆盖新内容', async () => {
  api.taskFields = async () => conditional([number('approved')])
  const pending = []
  api.previewTaskFields = (_, input) => new Promise((resolve, reject) => pending.push({ input, resolve, reject }))
  const sent = [], p = panel({ onSave: value => sent.push(value) })
  try {
    await settle(); p.state.edit({ approved: '20' }); await wait(); p.state.edit({ approved: '6' }); await wait()
    pending[1].resolve(conditional([number('approved')])); await settle()
    pending[0].resolve(conditional([number('approved'), reason])); await settle()
    assert.deepEqual(p.state.schema.fields.map(field => field.key), ['approved'])
    p.state.edit({ approved: '40' }); await wait(); pending[2].reject({ message: '网络中断' }); await settle()
    assert.equal(p.state.previewError, '网络中断'); p.state.save(); assert.equal(sent.length, 0); assert.equal(p.state.values.approved, '40')
    const retry = p.state.preview(); pending[3].resolve(conditional([number('approved'), reason])); await retry
    assert.equal(p.state.previewError, ''); assert.equal(p.state.schema.fields.length, 2)
    p.state.edit({ approved: '41' }); p.props.task = { taskId: 'task', version: 3 }; p.props.scopeKey = 'demo:other'; await wait()
    assert.equal(pending.length, 4); assert.equal(p.state.schema.fields.length, 1)
  } finally { p.close() }
})

test('申请版本变化后不能保存旧内容，任务更新后重新读取', async () => {
  api.taskFields = async () => editable(4)
  const sent = [], p = panel({ onSave: value => sent.push(value) })
  try {
    await settle(); assert.equal(p.state.stale, true)
    p.state.values = { approved: '20' }; p.state.save(); assert.equal(sent.length, 0)
    p.props.task = { taskId: 'task', version: 4 }; await settle()
    assert.equal(p.state.stale, false); assert.deepEqual(p.state.values, { approved: '10' })
  } finally { p.close() }
})

test('字段和回执须属于原任务，修改记录切换申请后不保留旧内容', async () => {
  assert.throws(() => rules.readEditableFields(editable(), 'other'))
  const receipt = { taskId: 'task', applicationId: 'a', applicationVersion: 4, auditEventId: 'e' }
  rules.validateTaskFieldsReceipt(receipt, 'task', { expectedVersion: 3, values: {} })
  assert.throws(() => rules.validateTaskFieldsReceipt({ ...receipt, applicationVersion: 5 }, 'task', { expectedVersion: 3, values: {} }))
  const pending = []
  api.fieldChanges = id => new Promise(resolve => pending.push({ id, resolve }))
  const change = { id: 'c', roundNo: 1, nodeName: '财务', actor: 'finance', changedAt: '2026-12-22T00:00:00Z', formSchema: editable().formSchema, before: { approved: null }, after: { approved: '1' } }
  const p = mount(Changes, { applicationId: 'a', scopeKey: 'demo:x', version: 1 })
  try {
    p.props.applicationId = 'b'
    pending[1].resolve([]); await settle(); pending[0].resolve([change]); await settle()
    assert.deepEqual(p.state.changes, [])
  } finally { p.close() }
})

test('设计时只允许可由审批人维护的顶层字段授权填写', () => {
  const access = { nodeAccess: { finance: 'EDITABLE' } }
  const errors = fields => forms.validateFormSchema({ schemaVersion: 3, fields }).fields.at(-1).nodeAccess
  assert.equal(errors([number('a', access)]), undefined)
  assert.ok(errors([{ key: 'f', label: 'f', type: 'ATTACHMENT', required: false, ...access }]))
  assert.ok(errors([number('a'), number('b', { ...access, calculation: { operation: 'SUM', operands: ['a'] } })]))
  assert.equal(rules.hasEditableFields({ schemaVersion: 1, fields: [number('a', access)] }), true)
  assert.equal(rules.hasEditableFields({ schemaVersion: 1, fields: [number('a', { nodeAccess: { finance: 'HIDDEN' } })] }), false)
})
