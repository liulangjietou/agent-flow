import test from 'node:test'
import assert from 'node:assert/strict'
import { createRenderer, reactive } from 'vue'
const rules = await import(process.env.AGENTFLOW_TEST_FORM_RULES)
const forms = await import(process.env.AGENTFLOW_TEST_FORM_SCHEMA_RULES)
const choices = await import(process.env.AGENTFLOW_TEST_ORGANIZATION_CHOICES)
const { api } = await import(process.env.AGENTFLOW_TEST_API)
const { default: Fields } = await import(process.env.AGENTFLOW_TEST_FORMFIELDSPANEL)
const { default: Rules } = await import(process.env.AGENTFLOW_TEST_FIELDRULESPANEL)
const { default: Choice } = await import(process.env.AGENTFLOW_TEST_ORGANIZATIONCHOICEFIELDPANEL)
const originalApi = { ...api }
const PERSON = '11111111-1111-1111-1111-111111111111', OTHER = '22222222-2222-2222-2222-222222222222'
const settle = () => new Promise(resolve => setImmediate(resolve))
const renderer = createRenderer({ createComment: () => ({}), insert() {}, remove() {}, parentNode: () => null, nextSibling: () => null })
function mount(component, initial, handlers = {}) {
  const props = reactive(initial)
  const app = renderer.createApp({ ...component, setup: (_, context) => component.setup(props, context), render: () => null }, { ...props, ...handlers })
  const instance = app.mount({})
  return { props, state: instance.$.setupState, close: () => app.unmount() }
}
const field = (key, type, extra = {}) => ({ key, label: key, type, required: false, ...extra })
const number = key => field(key, 'NUMBER')
const calculated = (key, operation, operands, extra = {}) => field(key, 'NUMBER', { calculation: { operation, operands, ...extra } })
const purchase = [field('items', 'TABLE', { columns: [number('price'), number('quantity'), calculated('line', 'MULTIPLY', ['price', 'quantity'], { scale: 2 })] }),
  number('shipping'), calculated('total', 'SUM', ['items.line', 'shipping'])]

test('明细小计与合计和服务端使用同样的十进制结果', () => {
  const { values } = rules.applyFormRules(purchase, { shipping: '0.10', total: '999', items: [{ price: '33.335', quantity: '3', line: '1' }, { price: '10' }] })
  assert.equal(values.total, '100.11')
  assert.deepEqual(values.items, [{ price: '33.335', quantity: '3', line: '100.01' }, { price: '10' }])
  assert.deepEqual(rules.applyFormRules(purchase, { total: '999' }).values, {})
  const calculate = (operation, operands, scale) => rules.calculate({ operation, operands: operands.map((_, i) => 'v' + i), scale }, new Map(operands.map((value, i) => ['v' + i, value])))
  assert.equal(calculate('SUBTRACT', ['0.3', '0.1', '0.2']), '0.0')
  assert.equal(calculate('SUBTRACT', ['1', '2.005'], 2), '-1.01', '负数按绝对值四舍五入，与 HALF_UP 一致')
  assert.equal(calculate('SUM', ['1.5'], 3), '1.500')
  assert.equal(calculate('MULTIPLY', ['99999999999999999999', '3']), '299999999999999999997')
  assert.equal(calculate('DAYS', ['2028-02-28', '2028-03-01']), '3')
})

test('条件不满足的字段不要求填写，已有内容会清除，并逐级影响后面的字段', () => {
  const schema = { schemaVersion: 3, fields: [field('kind', 'SELECT', { required: true, options: [{ value: 'TRAVEL', label: '差旅' }, { value: 'OTHER', label: '其他' }] }),
    field('city', 'TEXT', { required: true, visibleWhen: 'kind == "TRAVEL"' }), field('hotel', 'TEXT', { required: true, visibleWhen: 'city EXISTS' })] }
  assert.deepEqual(rules.applyFormRules(schema.fields, { kind: 'OTHER', city: '上海', hotel: '甲' }).values, { kind: 'OTHER' })
  assert.deepEqual(forms.validatePayload(schema, { kind: 'OTHER', city: '上海' }, true), {})
  assert.deepEqual(forms.validatePayload(schema, { kind: 'TRAVEL' }, true), { city: 'REQUIRED' })
  assert.deepEqual(forms.displayFields(schema, { kind: 'OTHER' }).map(entry => entry.key), ['kind'])
})

test('设计时拒绝引用后面的字段、类型不符和敏感信息外泄', () => {
  const errors = fields => forms.validateFormSchema({ schemaVersion: 3, fields }).fields
  assert.ok(errors([field('a', 'TEXT', { visibleWhen: 'b EXISTS' }), number('b')])[0].visibleWhen)
  assert.ok(errors([calculated('a', 'SUM', ['b']), number('b')])[0].calculation)
  assert.ok(errors([field('a', 'TEXT'), calculated('b', 'SUM', ['a'])])[1].calculation)
  assert.ok(errors([field('a', 'NUMBER', { sensitive: true }), calculated('b', 'SUM', ['a'])])[1].calculation)
  assert.deepEqual(errors([field('a', 'NUMBER', { sensitive: true }), { ...calculated('b', 'SUM', ['a']), sensitive: true }]), [{}, {}])
  assert.deepEqual(errors(purchase), [{}, {}, {}])
  assert.ok(forms.validateFormSchema({ schemaVersion: 2, fields: purchase }).schema.length)
})

test('填写组件即时重算、按选项顺序保存多选，计算结果不接受直接编辑', () => {
  const sent = [], schema = { schemaVersion: 3, fields: [...purchase, field('tags', 'MULTI_SELECT', { options: [{ value: 'a', label: '甲' }, { value: 'b', label: '乙' }] })] }
  const p = mount(Fields, { schema, modelValue: { tags: ['b'], shipping: '1' }, readonly: false, disabled: false, errors: {}, fieldPrefix: '' }, { 'onUpdate:modelValue': value => sent.push(value) })
  try {
    p.state.change(schema.fields[0], [{ price: '2', quantity: '3' }])
    assert.equal(sent.at(-1).total, '7.00')
    p.state.toggle(schema.fields[3], 'a', { target: { checked: true } })
    assert.deepEqual(sent.at(-1).tags, ['a', 'b'])
    const count = sent.length; p.props.disabled = true
    p.state.toggle(schema.fields[3], 'a', { target: { checked: false } }); assert.equal(sent.length, count)
  } finally { p.close() }
})

test('计算配置只提供前面的字段，切换方式时保留仍然有效的来源', () => {
  const changes = [], earlier = [number('a'), number('b'), field('from', 'DATE'), field('to', 'DATE')]
  const p = mount(Rules, { field: calculated('c', 'SUM', ['b']), earlier, order: 5, disabled: false, errors: {} }, { onChange: value => changes.push(value.calculation) })
  try {
    p.state.chooseOperation({ target: { value: 'SUBTRACT' } }); assert.deepEqual(changes.at(-1), { operation: 'SUBTRACT', operands: ['b', 'a'] })
    p.state.chooseOperation({ target: { value: 'DAYS' } }); assert.deepEqual(changes.at(-1), { operation: 'DAYS', operands: ['from', 'to'] })
    p.state.chooseOperation({ target: { value: '' } }); assert.equal(changes.at(-1), undefined)
  } finally { p.close() }
})

test('同一批名称合并读取，已停用和不存在的对象有明确提示', async () => {
  const requests = []
  api.organizationChoiceNames = async (kind, ids) => { requests.push(ids); return [{ id: PERSON, kind, label: '张三', detail: '财务部', active: false }] }
  const first = mount(Choice, { kind: 'PERSON', modelValue: PERSON, readonly: true }), second = mount(Choice, { kind: 'PERSON', modelValue: OTHER, readonly: true })
  try {
    await settle(); await settle()
    assert.deepEqual(requests, [[PERSON, OTHER]])
    assert.equal(first.state.display, '张三 · 财务部（已停用）'); assert.equal(second.state.display, '找不到此人员')
    assert.throws(() => choices.readChoices([{ id: PERSON, kind: 'DEPARTMENT', label: 'x', detail: null, active: true }], 'PERSON'))
  } finally { first.close(); second.close(); Object.assign(api, originalApi) }
})

test('查找结果只接受最后一次请求，选中后保存标识', async () => {
  const sent = [], pending = []
  api.organizationChoices = (kind, name) => new Promise(resolve => pending.push({ name, resolve }))
  const p = mount(Choice, { kind: 'PERSON', modelValue: '', disabled: false }, { 'onUpdate:modelValue': value => sent.push(value) })
  try {
    p.state.search = '张'; const old = p.state.load(); p.state.search = '李'; const latest = p.state.load()
    pending[1].resolve([{ id: OTHER, kind: 'PERSON', label: '李四', detail: null, active: true }]); await latest
    pending[0].resolve([{ id: PERSON, kind: 'PERSON', label: '张三', detail: null, active: true }]); await old
    assert.deepEqual(p.state.results.map(item => item.label), ['李四'])
    p.state.choose(p.state.results[0]); assert.deepEqual(sent, [OTHER]); assert.equal(p.state.results.length, 0)
  } finally { p.close(); Object.assign(api, originalApi) }
})
