import test from 'node:test'
import assert from 'node:assert/strict'
import { pathToFileURL } from 'node:url'

let currentToken = 'test-token'
globalThis.localStorage = { getItem: () => currentToken }
const { api, writeRequests } = await import(pathToFileURL(process.env.AGENTFLOW_TEST_API))
const body = { key: 'expense', name: '费用审批', graph: { nodes: [], edges: [] } }

test('历史通知或任务已不可读时用中文说明不可访问，保留404而不透露记录是否存在', async () => {
  writeRequests.setActor({ tenantId: 'demo', userId: 'missing-record-notice' })
  const paths = []
  globalThis.fetch = async url => {
    paths.push(url)
    return Response.json({ code: 'NOT_FOUND', message: 'Application not found' }, { status: 404 })
  }
  for (const read of [() => api.application('past-app'), () => api.applicationRounds('past-app'), () => api.task('past-task', new AbortController().signal)]) {
    await assert.rejects(read(), failure => {
      assert.equal(failure.status, 404)
      assert.equal(failure.code, 'NOT_FOUND')
      assert.equal(failure.message, '记录不存在或当前账号无权查看，请刷新列表或返回原入口。')
      return true
    })
  }
  assert.deepEqual(paths, ['/api/v1/applications/past-app', '/api/v1/applications/past-app/rounds', '/api/v1/tasks/past-task'])
  assert.equal(writeRequests.pending().length, 0)
})

test('版本停用响应丢失后保留原修订、原因与幂等键，禁止改成恢复请求', async () => {
  writeRequests.setActor({ tenantId: 'demo', userId: 'availability-recovery' })
  const sent = [], body = { expectedRevision: 3, startEnabled: false, reason: '制度调整' }
  globalThis.fetch = async (url, init) => {
    sent.push({ url, ...init })
    if (sent.length === 1) throw new TypeError('lost')
    return Response.json({ id: 'definition', revision: 4, startEnabled: false })
  }
  await assert.rejects(api.changeDefinitionAvailability('definition', body))
  await assert.rejects(api.changeDefinitionAvailability('definition', { ...body, startEnabled: true }), error => error.code === 'PENDING_REQUEST_CHANGED')
  const recovered = await writeRequests.recover(writeRequests.pending()[0].id)
  assert.equal(recovered.result.startEnabled, false)
  assert.equal(sent[0].url, '/api/v1/process-definitions/definition/availability')
  assert.equal(sent[0].body, sent[1].body)
  assert.equal(sent[0].headers.get('Idempotency-Key'), sent[1].headers.get('Idempotency-Key'))
  assert.equal(writeRequests.pending().length, 0)
})

test('作废响应丢失后只恢复原版本和说明，不新建动作或修改请求', async () => {
  writeRequests.setActor({ tenantId: 'demo', userId: 'cancel-recovery' })
  const sent = [], body = { expectedVersion: 7, comment: '计划已取消' }
  globalThis.fetch = async (url, init) => {
    sent.push({ url, ...init })
    if (sent.length === 1) throw new TypeError('lost')
    return Response.json({ id: 'app/one', status: 'CANCELLED', version: 8 })
  }
  await assert.rejects(api.cancelApplication('app/one', body))
  body.comment = '后续修改'
  await assert.rejects(api.cancelApplication('app/one', body), error => error.code === 'PENDING_REQUEST_CHANGED')
  const result = await writeRequests.recover(writeRequests.pending()[0].id)
  assert.equal(sent.length, 2)
  assert.equal(sent[0].url, '/api/v1/applications/app%2Fone/cancel')
  assert.equal(sent[0].method, 'POST')
  assert.equal(sent[1].body, sent[0].body)
  assert.deepEqual(JSON.parse(sent[1].body), { expectedVersion: 7, comment: '计划已取消' })
  assert.equal(sent[0].headers.get('Idempotency-Key'), sent[1].headers.get('Idempotency-Key'))
  assert.equal(result.result.status, 'CANCELLED')
  assert.equal(writeRequests.pending().length, 0)
})

test('包含版本化表单的失败请求保留原字节和小数表示，恢复不采用后续编辑', async () => {
  writeRequests.setActor({ tenantId: 'demo', userId: 'schema-recovery' })
  const schemaBody = { ...body, formSchema: { schemaVersion: 1, fields: [{ key: 'amount', label: '金额', type: 'NUMBER', required: true, minimum: '000.00' }] } }
  const original = JSON.stringify(schemaBody)
  const sent = []
  globalThis.fetch = async (_url, init) => {
    sent.push(init)
    if (sent.length === 1) throw new TypeError('lost')
    return Response.json({ id: 'schema-draft', formSchema: JSON.parse(original).formSchema })
  }
  await assert.rejects(api.definition(schemaBody))
  schemaBody.formSchema.fields[0].label = '后续修改'
  await assert.rejects(api.definition(schemaBody), error => error.code === 'PENDING_REQUEST_CHANGED')
  const result = await writeRequests.recover(writeRequests.pending()[0].id)
  assert.equal(sent.length, 2)
  assert.equal(sent[0].body, original)
  assert.equal(sent[1].body, original)
  assert.equal(sent[0].headers.get('Idempotency-Key'), sent[1].headers.get('Idempotency-Key'))
  assert.equal(result.result.formSchema.fields[0].minimum, '000.00')
})

test('表单422保留字段错误并结束原请求，修改后使用新键', async () => {
  writeRequests.setActor({ tenantId: 'demo', userId: 'form-errors' })
  const sent = []
  globalThis.fetch = async (_url, init) => {
    sent.push(init)
    if (sent.length === 1) return Response.json({ code: 'FORM_VALIDATION_FAILED', details: { fieldErrors: { amount: 'REQUIRED' } } }, { status: 422 })
    return Response.json({ id: 'app' })
  }
  await assert.rejects(api.updateApplication('app', { expectedVersion: 1, title: '金额', payload: {} }), error => error.status === 422 && error.details.fieldErrors.amount === 'REQUIRED' && error.message.includes('字段'))
  assert.equal(writeRequests.pending().length, 0)
  await api.updateApplication('app', { expectedVersion: 1, title: '金额', payload: { amount: '9007199254740993.01' } })
  assert.notEqual(sent[0].headers.get('Idempotency-Key'), sent[1].headers.get('Idempotency-Key'))
  assert.equal(JSON.parse(sent[1].body).payload.amount, '9007199254740993.01')
})

test('响应丢失后再次保存复用原请求键，不创建第二份草稿', async () => {
  writeRequests?.setActor({ tenantId: 'demo', userId: 'same-key', roles: [] })
  const sent = []
  globalThis.fetch = async (_url, init) => {
    sent.push(init)
    if (sent.length === 1) throw new TypeError('connection lost')
    return Response.json({ id: 'one-draft' })
  }
  await assert.rejects(api.definition(body))
  await api.definition(body)
  assert.ok(sent[0].headers.get('Idempotency-Key'), '业务写请求必须带请求键')
  assert.equal(sent[0].headers.get('Idempotency-Key'), sent[1].headers.get('Idempotency-Key'))
  assert.equal(sent[0].body, sent[1].body)
})

test('未确认时修改正文会被阻止，恢复只发送原正文', async () => {
  writeRequests.setActor({ tenantId: 'demo', userId: 'changed-body' })
  const sent = []
  globalThis.fetch = async (url, init) => {
    sent.push({ url, ...init })
    if (sent.length === 1) throw new TypeError('lost')
    return Response.json({ id: 'original-draft' })
  }
  await assert.rejects(api.definition(body))
  await assert.rejects(api.definition({ ...body, name: '已修改' }), error => error.code === 'PENDING_REQUEST_CHANGED')
  assert.equal(sent.length, 1)
  const recovered = await writeRequests.recover(writeRequests.pending()[0].id)
  assert.equal(recovered.result.id, 'original-draft')
  assert.equal(sent[1].body, sent[0].body)
  assert.equal(sent[1].headers.get('Idempotency-Key'), sent[0].headers.get('Idempotency-Key'))
  assert.equal(writeRequests.pending().length, 0)
})

test('同一原请求的并发调用共享执行，成功后的新操作使用新键', async () => {
  writeRequests.setActor({ tenantId: 'demo', userId: 'concurrent' })
  const sent = []
  let complete
  globalThis.fetch = async (_url, init) => {
    sent.push(init)
    if (sent.length === 1) await new Promise(resolve => { complete = resolve })
    return Response.json({ id: 'draft' })
  }
  const first = api.definition(body)
  const second = api.definition(body)
  assert.equal(first, second)
  await Promise.resolve()
  assert.equal(sent.length, 1)
  complete()
  await Promise.all([first, second])
  await api.definition(body)
  assert.notEqual(sent[0].headers.get('Idempotency-Key'), sent[1].headers.get('Idempotency-Key'))
})

for (const failure of ['503', 'text-read', 'invalid-json', 'empty-body']) {
  test(`${failure} 后保留原键并允许用户主动恢复`, async () => {
    writeRequests.setActor({ tenantId: 'demo', userId: failure })
    const sent = []
    globalThis.fetch = async (_url, init) => {
      sent.push(init)
      if (sent.length > 1) return Response.json({ id: 'saved' })
      if (failure === '503') return Response.json({ code: 'DEPENDENCY_UNAVAILABLE' }, { status: 503 })
      if (failure === 'text-read') return { ok: true, text: async () => { throw new TypeError('body disconnected') } }
      return new Response(failure === 'invalid-json' ? '{' : '', { status: 200 })
    }
    await assert.rejects(api.updateApplication('app', { expectedVersion: 1, title: '原始标题', payload: { amount: null } }))
    assert.equal(writeRequests.pending().length, 1)
    await writeRequests.recover(writeRequests.pending()[0].id)
    assert.equal(sent[0].headers.get('Idempotency-Key'), sent[1].headers.get('Idempotency-Key'))
    assert.equal(sent[0].body, sent[1].body)
  })
}

for (const [status, code, phrase] of [[409, 'IDEMPOTENCY_KEY_REUSED', '其他内容'], [409, 'IDEMPOTENCY_KEY_EXPIRED', '期限已过'], [409, 'CONCURRENCY_CONFLICT', '重新加载'], [403, 'FORBIDDEN', '没有执行']]) {
  test(`${code} 使用中文说明并结束当前请求键`, async () => {
    writeRequests.setActor({ tenantId: 'demo', userId: code })
    const sent = []
    globalThis.fetch = async (_url, init) => {
      sent.push(init)
      return sent.length === 1 ? Response.json({ code, message: 'English server message' }, { status }) : Response.json({ id: 'ok' })
    }
    await assert.rejects(api.definition(body), error => error.code === code && error.message.includes(phrase))
    assert.equal(writeRequests.pending().length, 0)
    await api.definition(body)
    assert.notEqual(sent[0].headers.get('Idempotency-Key'), sent[1].headers.get('Idempotency-Key'))
  })
}

test('发布第二步丢失响应时仅恢复原发布，不再保存草稿或改变查询版本', async () => {
  writeRequests.setActor({ tenantId: 'demo', userId: 'publish-stage' })
  const sent = []
  globalThis.fetch = async (url, init) => {
    sent.push({ url, ...init })
    if (sent.length === 2) throw new TypeError('publish response lost')
    return Response.json({ id: 'flow', revision: 7 })
  }
  const saved = await api.updateDefinition('flow', { name: body.name, graph: body.graph, expectedRevision: 6 })
  await assert.rejects(api.publishDefinition(saved.id, saved.revision))
  await assert.rejects(api.publishDefinition(saved.id, 8), error => error.code === 'PENDING_REQUEST_CHANGED')
  await writeRequests.recover(writeRequests.pending()[0].id)
  assert.equal(sent.filter(item => item.method === 'PUT').length, 1)
  assert.equal(sent.length, 3)
  assert.equal(sent[1].url, sent[2].url)
  assert.ok(sent[2].url.endsWith('expectedRevision=7'))
  assert.equal(sent[1].headers.get('Idempotency-Key'), sent[2].headers.get('Idempotency-Key'))
})

test('创建申请的恢复不会自动提交，提交的恢复保持原申请和版本', async () => {
  writeRequests.setActor({ tenantId: 'demo', userId: 'application-stage' })
  const sent = []
  globalThis.fetch = async (url, init) => {
    sent.push({ url, ...init })
    if (sent.length === 1 || sent.length === 3) throw new TypeError('lost')
    return Response.json({ id: 'application-original', version: 1 })
  }
  await assert.rejects(api.createApplication({ businessNo: 'A', processKey: 'expense', definitionVersion: 1, title: '原申请', payload: {} }))
  await writeRequests.recover(writeRequests.pending()[0].id)
  assert.equal(sent.length, 2)
  assert.ok(sent.every(item => item.url.endsWith('/applications')))
  await assert.rejects(api.submitApplication('application-original', 1))
  await writeRequests.recover(writeRequests.pending()[0].id)
  assert.equal(sent.length, 4)
  assert.equal(sent[2].url, sent[3].url)
  assert.equal(sent[2].body, sent[3].body)
})

test('任务完成响应丢失后不自动批准，只在恢复时重发原任务原动作', async () => {
  writeRequests.setActor({ tenantId: 'demo', userId: 'task-recovery' })
  const sent = []
  globalThis.fetch = async (url, init) => {
    sent.push({ url, ...init })
    if (sent.length === 1) throw new TypeError('lost')
    return Response.json({ taskId: 'task-original', action: 'APPROVE', applicationStatus: 'IN_APPROVAL', version: 4, auditEventId: 'audit' })
  }
  await assert.rejects(api.taskAction('task-original', { action: 'APPROVE', expectedVersion: 3 }))
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(sent.length, 1)
  await assert.rejects(api.taskAction('task-original', { action: 'RETURN', expectedVersion: 3, comment: 'changed' }), error => error.code === 'PENDING_REQUEST_CHANGED')
  await writeRequests.recover(writeRequests.pending()[0].id)
  assert.equal(sent[1].body, sent[0].body)
  assert.equal(sent[1].url, sent[0].url)
})

test('同租户换用户与跨租户隔离，原用户重登可以恢复自己的请求', async () => {
  const sent = []
  globalThis.fetch = async (_url, init) => { sent.push(init); throw new TypeError('lost') }
  for (const [tenantId, userId] of [['tenant-a', 'alice'], ['tenant-a', 'bob'], ['tenant-b', 'alice']]) {
    writeRequests.setActor({ tenantId, userId })
    assert.equal(writeRequests.pending().length, 0)
    await assert.rejects(api.definition(body))
    assert.equal(writeRequests.pending().length, 1)
  }
  assert.equal(new Set(sent.map(init => init.headers.get('Idempotency-Key'))).size, 3)
  writeRequests.setActor(null)
  assert.equal(writeRequests.pending().length, 0)
  writeRequests.setActor({ tenantId: 'tenant-a', userId: 'alice' })
  globalThis.fetch = async (_url, init) => { sent.push(init); return Response.json({ id: 'original' }) }
  await writeRequests.recover(writeRequests.pending()[0].id)
  assert.equal(sent[3].headers.get('Idempotency-Key'), sent[0].headers.get('Idempotency-Key'))
})

test('服务端成功响应丢失后恢复遇到401，重新登录同账号仍用原键恢复', async () => {
  const actor = { tenantId: 'demo', userId: 'expired-token' }
  writeRequests.setActor(actor)
  currentToken = 'old-token'
  const sent = []
  globalThis.fetch = async (_url, init) => {
    sent.push(init)
    if (sent.length === 1) return Response.json({ code: 'DEPENDENCY_UNAVAILABLE' }, { status: 503 })
    if (sent.length === 2) return Response.json({ code: 'UNAUTHENTICATED' }, { status: 401 })
    return Response.json({ id: 'one-draft' })
  }
  await assert.rejects(api.definition(body))
  await assert.rejects(writeRequests.recover(writeRequests.pending()[0].id), error => error.status === 401)
  assert.equal(writeRequests.pending().length, 1, '401不能丢弃尚未确认的原请求')
  writeRequests.setActor(null)
  currentToken = 'renewed-token'
  writeRequests.setActor(actor)
  await writeRequests.recover(writeRequests.pending()[0].id)
  assert.equal(sent[0].headers.get('Idempotency-Key'), sent[2].headers.get('Idempotency-Key'))
  assert.equal(sent[2].headers.get('Authorization'), 'Bearer renewed-token')
  currentToken = 'test-token'
})

test('切用户后的旧响应不污染新页面，也不清理新用户未确认槽', async () => {
  writeRequests.setActor({ tenantId: 'demo', userId: 'old-actor' })
  let completeOld
  let calls = 0
  globalThis.fetch = async () => {
    if (++calls === 1) { await new Promise(resolve => { completeOld = resolve }); return Response.json({ id: 'old' }) }
    throw new TypeError('new actor network failure')
  }
  const old = api.definition(body)
  const oldFailure = assert.rejects(old, error => error.code === 'SESSION_CHANGED')
  await Promise.resolve()
  writeRequests.setActor(null)
  writeRequests.setActor({ tenantId: 'demo', userId: 'new-actor' })
  await assert.rejects(api.definition(body))
  const currentId = writeRequests.pending()[0].id
  completeOld()
  await oldFailure
  assert.equal(writeRequests.pending()[0].id, currentId)
  assert.equal(writeRequests.pending().length, 1)
})

test('8个业务写均带新键，校验和认证不附加业务幂等键', async () => {
  writeRequests.setActor({ tenantId: 'demo', userId: 'endpoint-contract' })
  const sent = []
  globalThis.fetch = async (url, init) => {
    sent.push({ url, ...init })
    return Response.json(url.endsWith('/actions') ? { taskId: 't', action: 'APPROVE', applicationStatus: 'IN_APPROVAL', version: 2, auditEventId: 'audit' } : { id: 'ok' })
  }
  await api.createApplication({ businessNo: 'A', processKey: 'p', definitionVersion: 1, title: 'a', payload: {} })
  await api.updateApplication('a', { expectedVersion: 1, title: 'a', payload: {} })
  await api.submitApplication('a', 1)
  await api.withdrawApplication('a', { expectedVersion: 2 })
  await api.taskAction('t', { action: 'APPROVE', expectedVersion: 1 })
  await api.definition(body)
  await api.updateDefinition('d', { name: 'd', graph: body.graph, expectedRevision: 0 })
  await api.publishDefinition('d', 1)
  assert.equal(new Set(sent.map(init => init.headers.get('Idempotency-Key'))).size, 8)
  assert.ok(sent.every(init => init.headers.get('Idempotency-Key')))
  await api.validateDefinition(body.graph)
  await api.login({ tenantId: 'demo', username: 'alice', password: 'demo' })
  await api.logout()
  assert.ok(sent.slice(8).every(init => !init.headers.has('Idempotency-Key')))
})

test('发布响应丢失后保留说明和原请求键，后续改写不会替换原发布事实', async () => {
  writeRequests.setActor({ tenantId: 'demo', userId: 'publication-recovery' })
  const sent = []
  globalThis.fetch = async (url, init) => {
    sent.push({ url, ...init })
    if (sent.length === 1) throw new TypeError('lost')
    return Response.json({ id: 'publication-draft', status: 'PUBLISHED', version: 2 })
  }
  await assert.rejects(api.publishDefinition('publication-draft', 3, '启用新审批规则\n保留旧实例。'))
  await assert.rejects(api.publishDefinition('publication-draft', 3, '另一说明'), error => error.code === 'PENDING_REQUEST_CHANGED')
  assert.equal(sent.length, 1)
  const recovered = await writeRequests.recover(writeRequests.pending()[0].id)
  assert.equal(recovered.result.version, 2)
  assert.equal(JSON.parse(sent[1].body).changeNote, '启用新审批规则\n保留旧实例。')
  assert.equal(sent[0].body, sent[1].body)
  assert.equal(sent[0].headers.get('Idempotency-Key'), sent[1].headers.get('Idempotency-Key'))
  assert.equal(writeRequests.pending().length, 0)
})

test('发布记录查询使用只读接口，说明校验失败后允许修正并重新发布', async () => {
  writeRequests.setActor({ tenantId: 'demo', userId: 'publication-note' })
  const sent = []
  globalThis.fetch = async (url, init) => {
    sent.push({ url, ...init })
    if (url.endsWith('/publication')) return Response.json({ recorded: false, publication: null })
    if (JSON.parse(init.body).changeNote === ' ') return Response.json({ code: 'INVALID_PUBLICATION_NOTE' }, { status: 422 })
    return Response.json({ id: 'draft', status: 'PUBLISHED' })
  }
  const abort = new AbortController()
  assert.deepEqual(await api.definitionPublication('draft', abort.signal), { recorded: false, publication: null })
  assert.equal(sent[0].signal, abort.signal)
  assert.equal(sent[0].headers.has('Idempotency-Key'), false)
  await assert.rejects(api.publishDefinition('draft', 0, ' '), error => error.status === 422 && error.message.includes('变更说明'))
  assert.equal(writeRequests.pending().length, 0)
  await api.publishDefinition('draft', 0, '补齐说明')
  assert.notEqual(sent[1].headers.get('Idempotency-Key'), sent[2].headers.get('Idempotency-Key'))
})

test('响应丢失后遇到 CSRF 失效仍保留原请求键，重新认证后只恢复原操作', async () => {
  writeRequests.setActor({ tenantId: 'demo', userId: 'csrf-recovery' })
  const sent = []
  globalThis.fetch = async (_url, init) => {
    sent.push(init)
    if (sent.length === 1) throw new TypeError('lost response')
    if (sent.length === 2) return Response.json({ code: 'CSRF_INVALID' }, { status: 403 })
    return Response.json({ id: 'original-draft' })
  }
  await assert.rejects(api.definition(body))
  const id = writeRequests.pending()[0].id
  await assert.rejects(writeRequests.recover(id), error => error.code === 'CSRF_INVALID')
  assert.equal(writeRequests.pending().length, 1)
  await writeRequests.recover(id)
  assert.equal(new Set(sent.map(request => request.headers.get('Idempotency-Key'))).size, 1)
  assert.equal(new Set(sent.map(request => request.body)).size, 1)
  assert.equal(writeRequests.pending().length, 0)
})

test('摘要生成及复核响应丢失后保留已选择来源、目标指纹和人工稿原字节', async () => {
  const cases = [
    { name: 'generate', invoke: body => api.generateAssist('app/one', body), path: '/api/v1/applications/app%2Fone/assist-runs',
      body: { taskId: 'task', expectedVersion: 2, targetDigest: 'a'.repeat(64), sourceIds: ['form:reason'] },
      mutate: body => { body.sourceIds.push('application:title') } },
    { name: 'review', invoke: body => api.reviewAssist('app/one', 'run/one', body), path: '/api/v1/applications/app%2Fone/assist-runs/run%2Fone/review',
      body: { taskId: 'task', expectedVersion: 2, expectedRunVersion: 3, action: 'ADOPT', acceptedText: '已核对的人工稿', comment: '保留原文' },
      mutate: body => { body.acceptedText = '后续编辑内容' } }
  ]
  for (const scenario of cases) {
    writeRequests.setActor({ tenantId: 'demo', userId: 'assist-' + scenario.name })
    const sent = [], original = JSON.stringify(scenario.body)
    globalThis.fetch = async (url, init) => {
      sent.push({ url, ...init })
      if (sent.length === 1) throw new TypeError('lost')
      return Response.json({ id: 'run', status: scenario.name === 'generate' ? 'QUEUED' : 'ADOPTED', version: 1 })
    }
    await assert.rejects(scenario.invoke(scenario.body))
    scenario.mutate(scenario.body)
    await assert.rejects(scenario.invoke(scenario.body), error => error.code === 'PENDING_REQUEST_CHANGED')
    await writeRequests.recover(writeRequests.pending()[0].id)
    assert.equal(sent.length, 2); assert.equal(sent[0].url, scenario.path)
    assert.equal(sent[0].body, original); assert.equal(sent[1].body, original)
    assert.equal(sent[0].headers.get('Idempotency-Key'), sent[1].headers.get('Idempotency-Key'))
    assert.equal(writeRequests.pending().length, 0)
  }
})

for (const [status, code, message, phrase, absent] of [
  [422, 'BUSINESS_NO_EXISTS', 'Business number already exists', '更换单号', 'already'],
  [400, 'INVALID_REQUEST', 'title:size must be between 0 and 256', '长度', 'must be'],
  [409, 'BUDGET_TARGET_CHANGED', 'Budget target changed', '刷新后重试', 'Budget target'],
  [422, 'SOME_RULE', '服务端给出的中文说明', '服务端给出的中文说明', 'SOME_RULE'],
  [500, 'INTERNAL_ERROR', 'Unexpected server error; report the traceId to the administrator', '追踪号 trace-1', 'Unexpected'],
  [503, 'DEPENDENCY_UNAVAILABLE', 'A required dependency is unavailable', '稍后重试', 'required']
]) {
  test(`${code} 不把英文服务端说明直接展示给用户`, async () => {
    globalThis.fetch = async () => Response.json({ code, message, traceId: 'trace-1' }, { status })
    await assert.rejects(api.applications(), error => error.code === code && error.message.includes(phrase) && !error.message.includes(absent))
  })
}

test('追踪号格式异常时不展示', async () => {
  globalThis.fetch = async () => Response.json({ code: 'INTERNAL_ERROR', message: 'x', traceId: '<b>bad</b>' }, { status: 500 })
  await assert.rejects(api.applications(), error => error.message.includes('INTERNAL_ERROR') && !error.message.includes('bad'))
})
