import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { reactive, ref } from 'vue'
import { nodes, renderHost, settle, text } from './render-host.mjs'

const { api } = await import(process.env.AGENTFLOW_TEST_API)
const { setup, components, render } = await import(process.env.AGENTFLOW_TEST_TASK_WORKBENCH)
const originalApi = { ...api }
const number = (key, extra = {}) => ({ key, label: key, type: 'NUMBER', required: false, ...extra })
const schema = { schemaVersion: 3, fields: [number('approved', { nodeAccess: { finance: 'EDITABLE' } })] }
const card = taskId => ({ taskId, title: '采购 ' + taskId, taskName: '财务复核', businessNo: 'NO-' + taskId, applicant: 'alice', processKey: 'buy', definitionVersion: 1, roundNo: 1, createdAt: '2026-12-23T00:00:00Z', assignee: 'finance' })

/** 用真实父页面函数和绑定装配导航、队列、填写与确认框，只替换网络、路由和无关子组件。 */
function workbench() {
  const host = renderHost(), { document, body, root, find } = host
  const calls = { tasks: [], saved: [], queries: [], refreshes: 0 }, server = { version: 3, approved: '10', fail: null }
  api.task = async taskId => { calls.tasks.push(taskId); return { taskId, applicationId: 'app-' + taskId, taskName: '财务复核', version: server.version } }
  api.application = async id => ({ id, version: server.version, formSchema: schema, payload: {} })
  api.taskPage = async params => { calls.queries.push(params); return { items: [card('one'), card('two')], total: 2 } }
  api.taskFields = async taskId => ({ taskId, applicationVersion: server.version, formSchema: schema, values: { approved: server.approved } })
  api.fillTaskFields = async (taskId, input) => { calls.saved.push({ taskId, input }); if (server.fail) throw server.fail; server.version++; server.approved = input.values.approved; return { taskId } }
  let guard = null
  const deps = { page: ref('workbench'), busy: ref(false), writesBlocked: ref(false), expenseTaskBusy: ref(false), actorScope: ref('demo:finance'), activeTask: ref(null), activeApplication: ref(null),
    api, router: { beforeEach(value) { guard = value; return () => {} } }, loggedIn: ref(true), notice: ref(''), errorMessage: cause => cause.message, refreshWorkspace: async () => { calls.refreshes++ },
    workspace: ref(null), confirmationReturnFocus: ref(null), taskFieldErrors: ref({}), actor: ref({ userId: 'finance' }), tenantId: ref('demo'), username: ref('finance'), taskCount: ref(2), unreadCount: ref(0),
    serverAvailable: ref(true), taskRefresh: ref(0), taskQueueView: ref('list'), pendingWrites: ref([]), requestLogout() {}, canInspectSystem: ref(false), canManageDefinitions: ref(false), canCashier: ref(false), canConfigureFinance: ref(false), canReadFinancialReports: ref(false) }
  let state
  host.mount({ components, setup() { const value = setup(deps); state = reactive(value); return value }, render })
  const view = { calls, server, state: () => state, document, guard: to => guard ? guard({ name: to }) : true,
    button: host.button, press: host.press,
    card: id => nodes(root).find(node => node.props['data-task-id'] === id),
    dialog: () => nodes(body).find(node => node.props.role === 'dialog'),
    async answer(label) { await view.press(view.button(label, body)) },
    submitQuery: async () => { nodes(root).find(node => node.tag === 'form' && node.props.class === 'task-filters').props.onSubmit({ preventDefault() {} }); await settle() },
    navigate: async target => { find('WorkspaceNavigation').emit('update:page', target); await settle() },
    search: () => nodes(root).find(node => node.props.type === 'search'), batch: () => find('TaskBatchPanel'), fields: () => find('FormFields'),
    async edit(value) { find('FormFields').emit('update:modelValue', { approved: value }); await settle() },
    async open(id) { await view.press(view.card(id)) },
    close() { host.close(); Object.assign(api, originalApi) } }
  return view
}
async function editing() { const view = workbench(); await settle(); await view.open('one'); await view.edit('25'); assert.equal(view.state().taskFieldsDirty, true); return view }
const shown = view => view.fields()?.attrs['model-value'].approved

// 每一项都是审批人主动离开当前填写的入口；done 判断原动作是否已经执行。
const entries = {
  '打开另一待办': { act: view => view.open('two'), done: view => view.state().activeTask?.taskId === 'two' },
  '重新打开当前待办': { act: view => view.open('one'), done: view => view.calls.tasks.length > 1 },
  '查询': { act: view => view.submitQuery(), done: view => view.calls.queries.length > 1 },
  '清空筛选': { act: view => view.press(view.button('清空筛选')), done: view => view.calls.queries.length > 1 },
  '批量面板': { act: view => view.press(view.button('批量领取')), done: view => !!view.batch() },
  '进入消息页': { act: view => view.navigate('notifications'), done: view => view.state().page === 'notifications' }
}
for (const [name, entry] of Object.entries(entries)) {
  test(`${name}：先确认，取消时填写和焦点不变，放弃后才执行`, async () => {
    const view = await editing()
    try {
      await entry.act(view)
      assert.ok(view.dialog(), '需要先确认'); assert.equal(entry.done(view), false); assert.equal(shown(view), '25')
      const origin = view.state().confirmationReturnFocus
      await view.answer('继续编辑')
      assert.equal(view.dialog(), undefined); assert.equal(entry.done(view), false); assert.equal(shown(view), '25')
      assert.equal(view.state().activeTask.taskId, 'one'); assert.equal(view.document.activeElement, origin); assert.equal(view.calls.saved.length, 0)
      await entry.act(view); await view.answer('放弃填写')
      assert.equal(entry.done(view), true); assert.equal(view.calls.saved.length, 0); assert.equal(view.state().taskFieldsDirty, false)
      assert.notEqual(shown(view), '25')
    } finally { view.close() }
  })
  test(`${name}：保存成功后才执行原动作`, async () => {
    const view = await editing()
    try {
      await entry.act(view); await view.answer('保存并继续')
      assert.deepEqual(view.calls.saved, [{ taskId: 'one', input: { expectedVersion: 3, values: { approved: '25' } } }])
      assert.equal(entry.done(view), true); assert.equal(view.dialog(), undefined)
    } finally { view.close() }
  })
}

test('清空筛选被取消时，已输入的筛选条件不变', async () => {
  const view = await editing()
  try {
    const search = view.search(); search.value = '采购'; search.listeners.input({ target: search }); await settle()
    await view.press(view.button('清空筛选')); await view.answer('继续编辑')
    assert.equal(view.search().value, '采购')
    await view.press(view.button('清空筛选')); await view.answer('放弃填写'); assert.equal(view.search().value, '')
  } finally { view.close() }
})

test('保存失败、结果未知或内容未通过校验时不离开，内容仍在', async () => {
  for (const cause of [{ status: 409, message: '申请版本已变化' }, { status: 0, message: '网络中断，结果待确认' }]) {
    const view = await editing()
    try {
      view.server.fail = cause
      await view.open('two'); await view.answer('保存并继续')
      assert.equal(view.state().activeTask.taskId, 'one'); assert.equal(shown(view), '25'); assert.equal(view.state().notice, cause.message); assert.equal(view.calls.tasks.length, 1)
    } finally { view.close() }
  }
  const view = await editing()
  try {
    await view.edit('不是数字'); await view.navigate('notifications'); await view.answer('保存并继续')
    assert.equal(view.state().page, 'workbench'); assert.equal(view.calls.saved.length, 0); assert.equal(shown(view), '不是数字')
    assert.equal(view.fields().attrs.errors.approved, 'INVALID_NUMBER'); assert.match(view.state().notice, /不能保存/)
  } finally { view.close() }
})

test('浏览器前进后退同样先确认，页面自身触发的地址同步不重复询问', async () => {
  const view = await editing()
  try {
    assert.equal(await view.guard('workbench'), true)
    let left = view.guard('notifications'); await settle(); assert.ok(view.dialog()); await view.answer('继续编辑')
    assert.equal(await left, false); assert.equal(shown(view), '25')
    left = view.guard('notifications'); await settle(); await view.answer('放弃填写'); assert.equal(await left, true)
  } finally { view.close() }
})

test('有操作待确认时不提供保存，正在处理时不离开也不丢内容', async () => {
  const view = await editing()
  try {
    view.state().writesBlocked = true; await view.navigate('notifications')
    assert.equal(nodes(view.dialog()).some(node => node.tag === 'button' && text(node).includes('保存并继续')), false)
    await view.answer('继续编辑'); view.state().writesBlocked = false
    view.state().busy = true; await view.navigate('notifications')
    assert.equal(view.dialog(), undefined); assert.equal(view.state().page, 'workbench'); assert.equal(shown(view), '25'); assert.match(view.state().notice, /稍候/)
  } finally { view.close() }
})

test('等待确认期间换账号，旧内容立即移除且原动作不再执行', async () => {
  const view = await editing()
  try {
    await view.open('two')
    view.state().actorScope = 'demo:other'; view.state().activeTask = null; view.state().activeApplication = null; await settle()
    assert.equal(view.fields(), null); assert.equal(view.state().taskFieldsDirty, false)
    await view.answer('保存并继续')
    assert.equal(view.calls.saved.length, 0); assert.deepEqual(view.calls.tasks, ['one'])
  } finally { view.close() }
})

test('保存时发现任务已不归本人办理，立即关闭并清除内容', async () => {
  for (const status of [403, 404]) {
    const view = await editing()
    try {
      view.server.fail = { status, message: '无权办理' }
      await view.navigate('notifications'); await view.answer('保存并继续')
      assert.equal(view.fields(), null); assert.equal(view.state().activeTask, null); assert.equal(view.state().taskFieldsDirty, false)
      assert.equal(view.calls.refreshes, 1); assert.match(view.state().notice, /不再由你办理/)
    } finally { view.close() }
  }
})

test('没有未保存内容时直接执行，刷新页面前由浏览器提示', async () => {
  const view = workbench()
  try {
    await settle(); await view.open('one'); await view.open('two')
    assert.equal(view.dialog(), undefined); assert.equal(view.state().activeTask.taskId, 'two')
    await view.navigate('notifications'); assert.equal(view.state().page, 'notifications')
  } finally { view.close() }
  const app = readFileSync(new URL('../src/App.vue', import.meta.url), 'utf8')
  assert.match(app.slice(app.indexOf('function warnBeforeUnload')).slice(0, 200), /if \(taskFieldsDirty\.value \|\|/)
})
