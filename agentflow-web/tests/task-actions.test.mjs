import test from 'node:test'
import assert from 'node:assert/strict'
const { taskActionInput, TaskRecipientsQuery } = await import(process.env.AGENTFLOW_TEST_TASK_ACTIONS)

const proxy = (id, principal = id) => ({ proxyId: id, revision: 1, definitionId: 'published', principalId: principal,
  principal, startsAt: new Date(Date.now() - 60_000).toISOString(), endsAt: new Date(Date.now() + 60_000).toISOString() })

test('代理决定固定明确依据，多名原审批人必须选择，原生权利不替代失效的显式选择', () => {
  const first = proxy('first', 'manager'), second = proxy('second', 'finance')
  const task = { version: 4, allowedActions: ['APPROVE', 'RETURN'], canActDirectly: false, proxyOptions: [first] }
  assert.equal(taskActionInput(task, 'APPROVE', '', '', []).proxyId, 'first')
  const multiple = { ...task, proxyOptions: [first, second] }
  assert.throws(() => taskActionInput(multiple, 'APPROVE', '', '', []), /选择.*代理/)
  assert.equal(taskActionInput(multiple, 'RETURN', '补材料', '', [], 'second').proxyId, 'second')
  const native = { ...multiple, canActDirectly: true }
  assert.equal(Object.hasOwn(taskActionInput(native, 'APPROVE', '', '', []), 'proxyId'), false)
  assert.equal(taskActionInput(native, 'APPROVE', '', '', [], 'first').proxyId, 'first')
  assert.throws(() => taskActionInput(native, 'APPROVE', '', '', [], 'missing'), /代理.*失效|代理.*不可用/)
})

test('过期或尚未开始的代理不能提交，代理不能领取或再委派', () => {
  const task = { version: 4, canActDirectly: false, allowedActions: ['APPROVE', 'CLAIM', 'DELEGATE'], proxyOptions: [proxy('first')] }
  assert.throws(() => taskActionInput(task, 'CLAIM', '', '', []), /代理.*不支持/)
  assert.throws(() => taskActionInput(task, 'DELEGATE', '', 'target', ['target']), /代理.*不支持/)
  for (const option of [{ ...proxy('first'), endsAt: new Date(Date.now() - 1_000).toISOString() },
    { ...proxy('first'), startsAt: new Date(Date.now() + 60_000).toISOString() }]) {
    assert.throws(() => taskActionInput({ ...task, proxyOptions: [option] }, 'APPROVE', '', '', []), /代理.*失效|代理.*不可用/)
  }
  assert.throws(() => taskActionInput({ ...task, proxyOptions: [] }, 'APPROVE', '', '', []), /代理.*失效|代理.*不可用/)
})

test('回交不携带伪造接收人，保留原版本并要求真实处理意见', () => {
  const task = { taskId: 'delegated', version: 3, owner: 'finance', allowedActions: ['RESOLVE'] }
  assert.throws(() => taskActionInput(task, 'APPROVE', '', '', []), /不允许/)
  assert.throws(() => taskActionInput(task, 'RESOLVE', ' ', '', []), /处理意见/)
  assert.deepEqual(taskActionInput(task, 'RESOLVE', ' 已核对 ', 'forged', []), { action: 'RESOLVE', expectedVersion: 3, comment: '已核对', targetUser: undefined })
  const ordinary = { ...task, version: 4, allowedActions: ['TRANSFER', 'DELEGATE'] }
  assert.throws(() => taskActionInput(ordinary, 'DELEGATE', '', 'missing', ['bob']), /可用/)
  assert.equal(taskActionInput(ordinary, 'TRANSFER', '', 'bob', ['bob']).targetUser, 'bob')
})

test('任务或账号切换取消接收人查询，迟到响应和失败不能回填', async () => {
  const pending = []
  const query = new TaskRecipientsQuery((id, signal) => new Promise((resolve, reject) => pending.push({ id, signal, resolve, reject })))
  const old = query.load('demo:finance', 'old')
  const fresh = query.load('demo:bob', 'new')
  assert.equal(pending[0].signal.aborted, true)
  pending[1].resolve(['manager']); await fresh
  pending[0].resolve(['alice']); await old
  assert.deepEqual(query.users, ['manager'])
  const late = query.load('demo:bob', 'new')
  query.clear(); pending[2].reject({ message: '旧面板错误' }); await late
  assert.deepEqual(query.users, []); assert.equal(query.error, ''); assert.equal(query.loading, false)
})

test('重新读取目录失败不保留过期人员，空会话不查询', async () => {
  let calls = 0
  const query = new TaskRecipientsQuery(async () => { if (++calls === 2) throw { message: '身份已失效' }; return ['bob'] })
  await query.load('demo:finance', 'task')
  await query.load('demo:finance', 'task')
  assert.deepEqual(query.users, []); assert.equal(query.error, '身份已失效')
  await query.load('', 'task'); assert.equal(calls, 2)
})

test('批准与回交响应丢失后复用原意见和幂等键，目录查询保持只读', async () => {
  globalThis.localStorage = { getItem: () => 'test-token' }
  const { api, writeRequests } = await import(process.env.AGENTFLOW_TEST_API)
  const reads = []
  globalThis.fetch = async (url, init) => { reads.push({ url, ...init }); return Response.json(['finance']) }
  const controller = new AbortController()
  await api.taskRecipients('task/1', controller.signal)
  assert.ok(reads[0].url.endsWith('/tasks/task%2F1/recipients'))
  assert.equal(reads[0].signal, controller.signal); assert.equal(reads[0].headers.has('Idempotency-Key'), false)
  writeRequests.setActor({ tenantId: 'demo', userId: 'bob' })
  for (const action of ['APPROVE', 'RESOLVE']) {
    const writes = []
    globalThis.fetch = async (_url, init) => {
      writes.push(init)
      if (writes.length === 1) throw new Error('lost response')
      return Response.json({ taskId: 'task', action, applicationStatus: 'IN_APPROVAL', version: 4, auditEventId: 'audit' })
    }
    const input = { action, expectedVersion: 3, comment: '原意见', ...(action === 'APPROVE' ? { proxyId: 'original-proxy' } : {}) }
    await assert.rejects(api.taskAction('task', input))
    await writeRequests.recover(writeRequests.pending()[0].id)
    assert.equal(writes[0].body, writes[1].body)
    assert.equal(JSON.parse(writes[1].body).comment, '原意见')
    assert.equal(JSON.parse(writes[1].body).proxyId, input.proxyId)
    assert.equal(writes[0].headers.get('Idempotency-Key'), writes[1].headers.get('Idempotency-Key'))
    assert.equal(writeRequests.pending().length, 0)
  }
})

const receipt = (action, applicationStatus, version, extra = {}) => ({ taskId: 'task', action, applicationStatus, version, auditEventId: 'audit', ...extra })
const accepted = {
  CLAIM: [['IN_APPROVAL', 4]], RELEASE: [['IN_APPROVAL', 4]], TRANSFER: [['IN_APPROVAL', 4]], DELEGATE: [['IN_APPROVAL', 4]], RESOLVE: [['IN_APPROVAL', 4]],
  // 批准可能只推进到下一节点，也可能同时完成整轮审批而再增加版本。
  APPROVE: [['IN_APPROVAL', 4], ['IN_APPROVAL', 6], ['APPROVED', 5], ['APPROVED', 7]],
  // 会签中的反对票未决定结果时，申请仍在审批。
  REJECT: [['REJECTED', 4], ['IN_APPROVAL', 4]], RETURN: [['RETURNED', 4]]
}
const refused = {
  CLAIM: [['APPROVED', 4], ['IN_APPROVAL', 5]], RELEASE: [['APPROVED', 4], ['IN_APPROVAL', 3]], TRANSFER: [['RETURNED', 4], ['IN_APPROVAL', 5]],
  DELEGATE: [['REJECTED', 4], ['IN_APPROVAL', 3]], RESOLVE: [['APPROVED', 5], ['IN_APPROVAL', 5]],
  APPROVE: [['REJECTED', 4], ['RETURNED', 4], ['IN_APPROVAL', 3], ['APPROVED', 4]], REJECT: [['APPROVED', 5], ['RETURNED', 4], ['REJECTED', 5]], RETURN: [['REJECTED', 4], ['IN_APPROVAL', 4], ['RETURNED', 3]]
}
const inputFor = action => ({ action, expectedVersion: 3, comment: '核对意见', ...(['TRANSFER', 'DELEGATE'].includes(action) ? { targetUser: 'bob' } : {}) })

test('每种任务动作只接受与原命令相符的回执，合法结果不误报', async () => {
  const { validateTaskActionReceipt } = await import(process.env.AGENTFLOW_TEST_TASK_ACTIONS)
  for (const [action, results] of Object.entries(accepted)) {
    for (const [status, version] of results) assert.doesNotThrow(() => validateTaskActionReceipt(receipt(action, status, version), 'task', inputFor(action)), `${action} ${status} ${version}`)
    const valid = receipt(action, ...results[0])
    const invalid = [null, {}, [], 'ok', { ...valid, taskId: 'other' }, { ...valid, action: action === 'APPROVE' ? 'REJECT' : 'APPROVE' }, { ...valid, version: String(valid.version) },
      ...['taskId', 'action', 'applicationStatus', 'version', 'auditEventId'].map(key => ({ ...valid, [key]: undefined })), ...refused[action].map(([status, version]) => receipt(action, status, version))]
    for (const value of invalid) assert.throws(() => validateTaskActionReceipt(value, 'task', inputFor(action)), error => error.code === 'RESPONSE_UNREADABLE' && error.status === 0, `${action} ${JSON.stringify(value)}`)
  }
})

test('审批回执无法核对时保留原请求，用原键恢复后只清除对应记录，切换账号不串单', async () => {
  globalThis.localStorage = { getItem: () => 'test-token' }
  const { api, writeRequests, bindAuthenticationActor } = await import(process.env.AGENTFLOW_TEST_API)
  const originalFetch = globalThis.fetch
  try {
    for (const action of Object.keys(accepted)) {
      const actor = { tenantId: 'demo', userId: 'receipt-' + action }, sent = []
      bindAuthenticationActor(actor)
      const body = receipt(action, ...accepted[action][0])
      globalThis.fetch = async (url, init) => { sent.push({ url, ...init }); return Response.json(sent.length <= 2 ? {} : body) }
      await assert.rejects(api.taskAction('task', inputFor(action)), error => error.code === 'RESPONSE_UNREADABLE', action)
      await assert.rejects(api.taskAction('other', inputFor(action)), error => error.code === 'RESPONSE_UNREADABLE', action)
      assert.equal(writeRequests.pending().length, 2)
      await assert.rejects(api.taskAction('task', { ...inputFor(action), comment: '改写意见' }), error => error.code === 'PENDING_REQUEST_CHANGED')
      bindAuthenticationActor({ tenantId: 'demo', userId: 'receipt-another' }); assert.equal(writeRequests.pending().length, 0)
      bindAuthenticationActor(actor)
      const recovered = await writeRequests.recover(writeRequests.pending().find(entry => entry.path === '/tasks/task/actions').id)
      assert.deepEqual(recovered.result, body)
      assert.equal(sent.length, 3); assert.equal(sent[2].url, sent[0].url); assert.equal(sent[2].body, sent[0].body)
      assert.equal(sent[2].headers.get('Idempotency-Key'), sent[0].headers.get('Idempotency-Key'))
      assert.deepEqual(writeRequests.pending().map(entry => entry.path), ['/tasks/other/actions'])
    }
  } finally { globalThis.fetch = originalFetch; bindAuthenticationActor(null) }
})
