import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { h, reactive } from 'vue'
import { nodes, renderHost, settle, text } from './render-host.mjs'

const { api, bindAuthenticationActor, writeRequests } = await import(process.env.AGENTFLOW_TEST_API)
const load = name => import(process.env.AGENTFLOW_TEST_API.replace(/api\.js$/, name + '.js'))
const access = await load('enterpriseAccess')
const component = async name => (await import(process.env[`AGENTFLOW_TEST_${name}RENDERED`])).default
const original = { ...api }
globalThis.localStorage ??= { getItem: () => 'local-token' }
const at = '2026-12-24T00:00:00Z'
const account = (extra = {}) => ({ id: 'a1', tenantId: 'demo', username: 'carol', displayName: '卡罗', roles: ['EMPLOYEE'], enabled: true, mfaEnabled: false, version: 3, createdAt: at, updatedAt: at, ...extra })
const item = (capability, state, extra = {}) => ({ capability, state, lastSucceededAt: null, lastFailedAt: null, message: '说明', targets: [], ...extra })
const status = (extra = {}) => ({ checkedAt: at, activeIssuer: null, activeClientId: null, savedProviders: 0, items: [item('LOCAL_LOGIN', 'VERIFIED', { lastSucceededAt: at }), item('MODEL', 'RUNNING', { targets: [{ purpose: 'default', providerId: 'local', model: 'model-a', host: 'models.example.com' }] })], ...extra })
const provider = (extra = {}) => ({ id: 'p1', providerKey: 'corp', displayName: '集团登录', issuerUri: 'https://sso.example.com', clientId: 'web', clientSecretConfigured: true, scopes: 'openid', enabled: true, version: 2, updatedBy: 'admin', updatedAt: at, ...extra })
const SECRET = 'JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP'

async function mount(name, extra = {}, stubs = {}, listeners = {}) {
  const host = renderHost(), view = await component(name)
  Object.assign(api, stubs)
  const props = reactive({ scopeKey: 'demo:admin', username: 'admin', refreshVersion: 0, locked: false, ...extra })
  host.mount({ setup: () => () => h(view, { ...props, ...listeners }) }); await settle()
  const labelled = label => nodes(host.root).find(node => node.props['aria-label'] === label)
  const input = (label, within = host.root) => nodes(nodes(within).find(node => node.tag === 'label' && text(node).startsWith(label))).find(node => node.tag === 'input')
  return Object.assign(host, { props, labelled, input, async type(label, value, within) { input(label, within).props['onUpdate:modelValue'](value); await settle() },
    async submit(label) { labelled(label).props.onSubmit({ preventDefault() {}, stopPropagation() {} }); await settle() }, shown: () => text(host.root), done() { host.close(); Object.assign(api, original) } })
}

test('读取时拒绝没有证据的已验证状态、重复能力和密钥原文', () => {
  assert.equal(access.readAccessStatus(status()).items.length, 2)
  for (const items of [[item('LOCAL_LOGIN', 'VERIFIED')], [item('OTHER', 'SAVED')], [item('MODEL', 'toString')], [item('MODEL', 'SAVED'), item('MODEL', 'SAVED')]]) assert.throws(() => access.readAccessStatus(status({ items })))
  assert.throws(() => access.readProviders([{ ...provider(), clientSecret: 'raw' }]))
  assert.throws(() => access.readOwnAccount({ local: true })); assert.deepEqual(access.readOwnAccount({ local: false }), { local: false, account: null })
  assert.throws(() => access.readEnrollment({ secret: SECRET, otpauthUri: 'https://example.com' }))
})

test('页面能力、状态与角色覆盖服务端全部取值', () => {
  const read = path => readFileSync(new URL('../../' + path, import.meta.url), 'utf8')
  const values = (source, name) => source.match(new RegExp(`enum ${name} \\{([^}]+)\\}`))[1].replace(/\/\*\*[^]*?\*\//g, '').split(',').map(value => value.trim()).filter(Boolean).sort()
  assert.deepEqual(values(read('agentflow-server/src/main/java/io/agentflow/system/AccessStatusService.java'), 'Capability'), Object.keys(access.accessCapabilities).sort())
  assert.deepEqual(values(read('agentflow-domain/src/main/java/io/agentflow/integration/IntegrationReadiness.java'), 'State'), Object.keys(access.accessStates).sort())
  assert.deepEqual(values(read('agentflow-common/src/main/java/io/agentflow/common/SystemRole.java'), 'SystemRole'), Object.keys(access.accountRoles).sort())
})

test('已保存的身份源只有与部署参数相同时才提示一致', () => {
  assert.match(access.providerEffect(provider(), status()), /没有启用企业登录/)
  assert.match(access.providerEffect(provider(), status({ activeIssuer: 'https://sso.example.com/', activeClientId: 'web' })), /参数一致/)
  assert.match(access.providerEffect(provider(), status({ activeIssuer: 'https://sso.example.com', activeClientId: 'other' })), /没有使用/)
  assert.match(access.newPasswordError('short1', 'short1'), /10 个字符/); assert.match(access.newPasswordError('1234567890', '1234567890'), /字母和数字/)
  assert.match(access.newPasswordError('LongPass2026', 'LongPass2027'), /不一致/); assert.equal(access.newPasswordError('LongPass2026', 'LongPass2026'), '')
})

test('状态卡区分未联调与已验证，读取失败时不保留旧结论', async () => {
  let fail = false; const opened = []
  const view = await mount('ENTERPRISEACCESS', {}, { accessStatus: async () => { if (fail) throw { message: '读取失败' }; return status() } }, { onOpen: page => opened.push(page) })
  try {
    assert.match(view.shown(), /联调已验证/); assert.match(view.shown(), /当前运行中，未联调/); assert.match(view.shown(), /models\.example\.com/)
    await view.press(view.button('查看运行结果')); assert.deepEqual(opened, ['operations'])
    fail = true; await view.press(view.button('重新读取'))
    assert.match(view.shown(), /读取失败/); assert.doesNotMatch(view.shown(), /model-a/)
  } finally { view.done() }
})

test('绑定密钥只在绑定期间显示，启用、取消、切换账号和离开后清除', async () => {
  let code
  const view = await mount('ACCOUNTSECURITY', {}, { ownAccount: async () => ({ local: true, account: account() }), enrollMfa: async () => ({ secret: SECRET, otpauthUri: 'otpauth://totp/x', accountVersion: 4 }),
    enableMfa: async value => { code = value; return account({ mfaEnabled: true, version: 5 }) } })
  const secret = () => view.shown().replace(/\s/g, '').includes(SECRET)
  try {
    await view.press(view.button('开始绑定')); assert.ok(secret())
    await view.press(view.button('取消绑定')); assert.ok(!secret())
    await view.press(view.button('开始绑定')); assert.ok(secret())
    view.props.scopeKey = 'demo:other'; await settle(); assert.ok(!secret())
    await view.press(view.button('开始绑定')); await view.type('验证器显示的', '123 456'); await view.submit('验证动态码')
    assert.equal(code, '123456'); assert.ok(!secret()); assert.match(view.shown(), /多因素认证已启用/); assert.ok(view.labelled('停用多因素认证'))
  } finally { view.done() }
})

test('绑定超过五分钟后密钥自动清除', async t => {
  const view = await mount('ACCOUNTSECURITY', {}, { ownAccount: async () => ({ local: true, account: account() }), enrollMfa: async () => ({ secret: SECRET, otpauthUri: 'otpauth://totp/x', accountVersion: 4 }) })
  try {
    t.mock.timers.enable({ apis: ['setTimeout'] })
    await view.press(view.button('开始绑定')); assert.ok(view.labelled('绑定密钥'))
    t.mock.timers.tick(access.MFA_SECRET_VISIBLE_MS); await settle()
    assert.equal(view.labelled('绑定密钥'), undefined); assert.match(view.shown(), /绑定已超时/)
  } finally { t.mock.timers.reset(); view.done() }
})

test('非本地账号会话没有口令和多因素入口，口令错误时保留在原页', async () => {
  let own = { local: false, account: null }, changed = 0
  const view = await mount('ACCOUNTSECURITY', {}, { ownAccount: async () => own, changeOwnPassword: async body => { if (body.currentPassword !== 'right') throw { message: '当前口令不正确' } } }, { 'onPassword-changed': () => changed++, onPasswordChanged: () => changed++ })
  try {
    assert.match(view.shown(), /不是用本地账号登录/); assert.equal(view.labelled('修改口令'), undefined)
    own = { local: true, account: account() }; view.props.refreshVersion++; await settle()
    await view.type('当前口令', 'wrong'); await view.type('新口令', 'LongPass2026'); await view.type('再次输入新口令', 'LongPass2026'); await view.submit('修改口令')
    assert.match(view.shown(), /当前口令不正确/); assert.equal(changed, 0)
    await view.type('当前口令', 'right'); await view.submit('修改口令'); assert.equal(changed, 1)
  } finally { view.done() }
})

test('管理员不能停用自己，角色修改携带页面看到的版本', async () => {
  const sent = []
  const view = await mount('LOCALACCOUNTS', {}, { localAccounts: async () => [account({ id: 'self', username: 'admin', displayName: '管理员', roles: ['ADMIN'] }), account()], updateLocalAccount: async (id, body) => sent.push([id, body]) })
  try {
    const rows = nodes(view.root).filter(node => node.tag === 'article')
    assert.equal(view.button('停用', rows[0]).props.disabled, true); assert.equal(view.button('停用', rows[1]).props.disabled, false)
    await view.press(view.button('修改角色', rows[1]))
    nodes(nodes(view.labelled('修改角色')).find(node => node.tag === 'label' && text(node) === '审批人')).find(node => node.tag === 'input').props.onChange(); await settle(); await view.submit('修改角色')
    assert.deepEqual(sent, [['a1', { enabled: true, roles: ['EMPLOYEE', 'APPROVER'], expectedVersion: 3 }]])
  } finally { view.done() }
})

test('修改身份源时留空密钥不提交密钥，删除需要再次确认', async () => {
  const saved = [], removed = []
  const view = await mount('OIDCPROVIDERS', { status: status() }, { oidcProviders: async () => [provider()], saveOidcProvider: async body => saved.push(body), deleteOidcProvider: async id => removed.push(id) })
  try {
    await view.type('标识', 'corp'); assert.match(view.shown(), /这个标识已经存在/); await view.submit('保存身份源'); assert.equal(saved.length, 0)
    await view.press(view.button('修改', nodes(view.root).find(node => node.tag === 'article'))); await view.submit('保存身份源')
    assert.equal('clientSecret' in saved[0], false); assert.equal(saved[0].expectedVersion, 2); assert.match(view.shown(), /当前登录方式没有变化/)
    await view.press(view.button('删除')); assert.equal(removed.length, 0); await view.press(view.button('确认删除')); assert.deepEqual(removed, ['p1'])
  } finally { view.done() }
})

test('归档必须先看影响，改动保留天数后需要重新统计', async () => {
  const runs = []
  const view = await mount('AUDITRETENTION', {}, { auditRetention: async () => ({ scheduledEnabled: false, defaultRetentionDays: 365, archivedTotal: 0, recentRuns: [] }),
    previewRetention: async days => ({ retentionDays: days, cutoffAt: at, eligibleCount: 2, more: false }), runRetention: async days => { runs.push(days); return { archivedCount: 2 } } })
  try {
    assert.throws(() => view.button('确认归档')); await view.submit('手动归档'); assert.match(view.shown(), /有 2 条可以归档/)
    await view.type('保留天数', '400'); assert.throws(() => view.button('确认归档'))
    await view.submit('手动归档'); await view.press(view.button('确认归档')); assert.deepEqual(runs, [400]); assert.match(view.shown(), /已归档 2 条/)
  } finally { view.done() }
})

test('含口令的写入不进入待恢复操作，结果未知时提示重新核对', async () => {
  bindAuthenticationActor({ tenantId: 'demo', userId: 'admin', roles: ['ADMIN'] })
  const previous = globalThis.fetch; let sent
  try {
    globalThis.fetch = async (_url, init) => { sent = init; throw new TypeError('offline') }
    await assert.rejects(api.createLocalAccount({ username: 'carol', displayName: '卡罗', password: 'LongPass2026', roles: ['EMPLOYEE'] }), error => /结果尚未确认/.test(error.message))
    assert.ok(sent.headers.get('Idempotency-Key')); assert.equal(writeRequests.pending().length, 0)
    globalThis.fetch = async () => Response.json({ code: 'UNAUTHENTICATED' }, { status: 401 })
    await assert.rejects(api.localLogin({ tenantId: 'demo', username: 'carol', password: 'x' }), error => /用户名或密码错误/.test(error.message))
    globalThis.fetch = async () => Response.json({ code: 'MFA_CODE_REQUIRED' }, { status: 401 })
    await assert.rejects(api.localLogin({ tenantId: 'demo', username: 'carol', password: 'x' }), error => /请输入验证器中的动态码/.test(error.message))
  } finally { globalThis.fetch = previous }
})
