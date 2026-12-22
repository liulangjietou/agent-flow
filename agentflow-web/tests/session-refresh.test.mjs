import test from 'node:test'
import assert from 'node:assert/strict'
const { createSessionKeeper } = await import(process.env.AGENTFLOW_TEST_SESSION_REFRESH)
const { api, bindAuthenticationActor } = await import(process.env.AGENTFLOW_TEST_API)
globalThis.localStorage = { getItem: () => null }
const settle = () => new Promise(resolve => setImmediate(resolve))
const session = (expiresAt, roles = ['EMPLOYEE']) => ({ actor: { tenantId: 'tenant-a', userId: 'one', roles }, expiresAt: new Date(expiresAt).toISOString() })

function keeper(refresh) {
  const state = { now: 0, timers: [], accepted: [], locks: 0, cancelled: 0 }
  state.keeper = createSessionKeeper({
    refresh, accept: value => state.accepted.push(value), now: () => state.now,
    schedule: (work, delay) => { state.timers.push({ work, delay }); return state.timers.length }, cancel: () => { state.cancelled++ },
    locks: { request: (_name, work) => { state.locks++; return work() } }
  })
  return state
}

test('读取到期时间后在到期前续期，并采用最新角色', async () => {
  const values = [session(600_000), session(1_200_000, ['EMPLOYEE', 'APPROVER'])]
  const state = keeper(async () => values.shift())
  state.keeper.start(); await settle()
  assert.equal(state.timers[0].delay, 510_000)
  state.now = 510_000; state.timers[0].work(); await settle()
  assert.deepEqual(state.accepted[1].actor.roles, ['EMPLOYEE', 'APPROVER'])
  assert.equal(state.timers[1].delay, 600_000)
  assert.equal(state.locks, 2)
})

test('不能续期时停止请求，暂时不可用时稍后重试', async () => {
  let status = 503
  const state = keeper(async () => { throw { status, code: 'X' } })
  state.keeper.start(); await settle()
  assert.equal(state.timers[0].delay, 30_000)
  status = 409; state.timers[0].work(); await settle()
  assert.equal(state.timers.length, 1); assert.equal(state.accepted.length, 0)
})

test('停止后丢弃迟到结果，超长和过短的会话都有等待边界', async () => {
  let resolve
  const late = keeper(() => new Promise(done => { resolve = done }))
  late.keeper.start(); late.keeper.stop(); resolve?.(session(600_000)); await settle()
  assert.equal(late.accepted.length, 0); assert.equal(late.timers.length, 0)
  const long = keeper(async () => session(1000 * 60 * 60 * 24 * 60)); long.keeper.start(); await settle()
  assert.equal(long.timers[0].delay, 6 * 60 * 60 * 1000)
  const short = keeper(async () => session(20_000)); short.keeper.start(); await settle()
  assert.equal(short.timers[0].delay, 15_000)
})

test('续期请求携带当前账号和防伪令牌，拒绝缺失或其他账号的响应', async () => {
  const options = { mode: 'OIDC', loginUrl: '/api/v1/auth/oidc/authorize/enterprise', csrfHeader: 'X-CSRF-TOKEN', csrfToken: 'csrf', sessionRefreshUrl: '/api/v1/auth/session/refresh' }
  globalThis.fetch = async () => Response.json(options)
  await api.authOptions(); bindAuthenticationActor({ tenantId: 'tenant-a', userId: 'one' })
  let sent, body = session(600_000)
  globalThis.fetch = async (url, init) => { sent = { url, ...init }; return Response.json(body) }
  assert.equal((await api.refreshSession()).expiresAt, body.expiresAt)
  assert.ok(sent.url.endsWith('/auth/session/refresh')); assert.equal(sent.method, 'POST')
  assert.equal(sent.headers.get('X-CSRF-TOKEN'), 'csrf'); assert.ok(sent.headers.get('X-AgentFlow-Actor'))
  for (const invalid of [{ ...body, expiresAt: 'soon' }, { ...body, actor: { ...body.actor, userId: 'two' } }, { ...body, actor: { ...body.actor, roles: 'ADMIN' } }]) {
    body = invalid
    await assert.rejects(api.refreshSession(), error => error.code === 'INVALID_RESPONSE')
  }
  globalThis.fetch = async () => Response.json({ ...options, sessionRefreshUrl: 'https://other.invalid/refresh' })
  await assert.rejects(api.authOptions(), error => error.code === 'AUTH_CONFIGURATION_INVALID')
  bindAuthenticationActor(null)
})
