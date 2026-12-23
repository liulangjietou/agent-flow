import test from 'node:test'
import assert from 'node:assert/strict'
import { createRenderer, reactive } from 'vue'
const { default: Panel } = await import(process.env.AGENTFLOW_TEST_DEFINITIONSTARTSCOPEPANEL)
const { api } = await import(process.env.AGENTFLOW_TEST_API)
const originalApi = { ...api }
const settle = () => new Promise(resolve => setImmediate(resolve))
const renderer = createRenderer({ createComment: () => ({}), insert() {}, remove() {}, parentNode: () => null, nextSibling: () => null })
const scope = (revision, rules) => ({ processKey: 'leave', revision, rules, options: [{ rule: 'user:bob', label: 'bob', memberCount: 1 }, { rule: 'role:FINANCE', label: '财务', memberCount: 2 }], history: [] })
function mount() {
  const props = reactive({ definitionId: 'one', scopeKey: 'demo:admin', locked: false })
  const app = renderer.createApp({ ...Panel, setup: (_, context) => Panel.setup(props, context), render: () => null }, { ...props })
  const instance = app.mount({})
  return { props, state: instance.$.setupState, close() { app.unmount(); Object.assign(api, originalApi) } }
}

test('添加人员后须填写说明，保存带上读取到的修订并显示新范围', async () => {
  const sent = []
  api.definitionStartScope = async () => scope(3, ['user:gone'])
  api.changeDefinitionStartScope = async (...args) => { sent.push(args); return scope(4, args[1].rules) }
  const p = mount()
  try {
    await settle(); assert.equal(p.state.dirty, false); assert.match(p.state.describe(['user:gone']), /已失效/); assert.equal(p.state.describe([]), '全员')
    p.state.choice = 'role:FINANCE'; p.state.add(); p.state.remove('user:gone'); assert.equal(p.state.dirty, true)
    await p.state.save(); assert.equal(sent.length, 0); assert.match(p.state.error, /说明/)
    p.state.reason = ' 仅财务使用 '; await p.state.save()
    assert.deepEqual(sent, [['one', { expectedRevision: 3, rules: ['role:FINANCE'], reason: '仅财务使用' }]])
    assert.equal(p.state.view.revision, 4); assert.equal(p.state.dirty, false); assert.match(p.state.notice, /全部版本/)
  } finally { p.close() }
})

test('切换流程后丢弃迟到结果，保存冲突保留已选人员', async () => {
  let release; const waiting = new Promise(resolve => { release = resolve })
  api.definitionStartScope = async id => id === 'one' ? waiting : scope(1, [])
  api.changeDefinitionStartScope = async () => { throw { status: 409, code: 'CONCURRENCY_CONFLICT', message: '内容已被其他操作更新' } }
  const p = mount()
  try {
    p.props.definitionId = 'two'; await settle(); release(scope(9, ['user:bob'])); await settle()
    assert.equal(p.state.view.revision, 1)
    p.state.choice = 'user:bob'; p.state.add(); p.state.reason = '限制'; await p.state.save()
    assert.match(p.state.error, /其他操作/); assert.deepEqual([...p.state.rules], ['user:bob']); assert.equal(p.state.reason, '限制')
  } finally { p.close() }
})
