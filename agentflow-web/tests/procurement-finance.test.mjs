import test from 'node:test'
import assert from 'node:assert/strict'
import { h, reactive } from 'vue'
import { nodes, renderHost, settle, text } from './render-host.mjs'

const { api, bindAuthenticationActor, writeRequests } = await import(process.env.AGENTFLOW_TEST_API)
const { default: Detail } = await import(process.env.AGENTFLOW_TEST_PROCUREMENT_LINKED)
const originalApi = { ...api }
const money = value => ({ value, currency: 'CNY' })
const digest = 'a'.repeat(64)
const voucher = () => ({ procurementPaymentId: 'pay', applicationId: 'app', businessNo: 'PP-1', roundNo: 2, legalEntityId: 'legal', accountingDate: '2026-12-23', amount: '100.00', currency: 'CNY', supplierReference: 'S-1', supplierName: '设备供应商',
  payableReference: 'AP-1', accrualVoucherReference: 'V-1', basisDigest: digest, lines: [{ lineNo: 1, role: 'SUPPLIER_PAYABLE', side: 'DEBIT', amount: '100.00', currency: 'CNY', supplierReference: 'S-1', payableReference: 'AP-1', sourceReference: 'V-1' },
    { lineNo: 2, role: 'BANK_CLEARING', side: 'CREDIT', amount: '100.00', currency: 'CNY', supplierReference: 'S-1', payableReference: 'AP-1', sourceReference: null }] })

function page(options = {}) {
  const host = renderHost(), server = { status: 'APPROVED', version: 5, revoke: true, ...options }, calls = { details: 0, downloads: [], vouchers: [], revokes: [] }, events = [], saved = []
  const createElement = tag => { assert.equal(tag, 'a'); const anchor = { click() { saved.push(anchor.download) } }; return anchor }
  host.document.createElement = createElement
  const url = { createObjectURL: URL.createObjectURL, revokeObjectURL: URL.revokeObjectURL }
  URL.createObjectURL = () => 'blob:test'; URL.revokeObjectURL = () => {}
  Object.assign(api, {
    procurementPayment: async () => { calls.details++; return { id: 'pay', applicationId: 'app', businessNo: 'PP-1', status: server.status, applicationVersion: server.version, requestVersion: 3, roundNo: 2, editable: false,
      content: { title: '设备款', purpose: '采购', legalEntityId: 'legal', supplierReference: 'S-1', payableReference: 'AP-1', amount: money('100.00') }, financialRound: { roundNo: 2 }, approval: { roundNo: 2, applicationVersion: 5, approvedBy: 'manager', approvedAt: '2026-12-22T00:00:00Z' } } },
    supplierFinance: async () => ({ requestId: 'pay', applicationId: 'app', roundNo: 2, applicationVersion: server.version, requestVersion: 3, approvedAmount: money('100.00'), review: null, authorization: null, hold: null,
      actions: { review: false, authorize: false, query: false, retry: false, retire: false, ...(server.revoke === undefined ? {} : { revoke: server.revoke }) } }),
    procurementVoucherDraft: async (...args) => { calls.vouchers.push(args.slice(0, 2)); return server.voucher ? server.voucher() : voucher() },
    downloadProcurementArchive: async (...args) => { calls.downloads.push(args.slice(0, 2)); if (server.downloadError) throw server.downloadError; return new Blob(['zip']) },
    revokeProcurementPayment: async (id, input) => { calls.revokes.push([id, input]); if (server.revokeError) { const cause = server.revokeError; server.onRevokeError?.(); throw cause } server.status = 'REVOKED'; server.version++; server.revoke = false; return {} }
  }, options.api)
  const props = reactive({ requestId: 'pay', applicationId: 'app', scopeKey: 'demo:finance', owner: false, locked: false })
  host.mount({ setup: () => () => h(Detail, { ...props, onChanged: () => events.push('changed'), onBusy: value => events.push(value) }) })
  const all = () => text(host.root)
  return Object.assign(host, { server, calls, props, events, saved, all, has: label => nodes(host.root).some(node => node.tag === 'button' && text(node).trim().startsWith(label)),
    reason(value) { const input = nodes(host.root).find(node => node.tag === 'textarea'); input.value = value; input.listeners.input({ target: input }) },
    async submit() { nodes(host.root).find(node => node.tag === 'form').props.onSubmit({ preventDefault() {} }); await settle() },
    done() { host.close(); Object.assign(URL, url); Object.assign(api, originalApi) } })
}

test('按已批准的真实轮次查看凭证并下载归档', async () => {
  const view = page()
  try {
    await settle(); await view.press(view.button('查看凭证草稿'))
    assert.deepEqual(view.calls.vouchers, [['pay', 2]]); assert.match(view.all(), /供应商应付/); assert.match(view.all(), /银行待清算/); assert.match(view.all(), /未提供/)
    await view.press(view.button('下载归档'))
    assert.deepEqual(view.calls.downloads, [['pay', 2]]); assert.deepEqual(view.saved, ['procurement-pay-round-2.zip']); assert.equal(view.events.at(-1), false)
  } finally { view.done() }
})

test('凭证借贷不平或轮次不符、归档响应异常时不展示也不保存，可以重试', async () => {
  for (const change of [value => { value.lines[1].amount = '99.00' }, value => { value.roundNo = 1 }, value => { value.lines = [] }]) {
    const view = page({ voucher: () => { const value = voucher(); change(value); return value } })
    try { await settle(); await view.press(view.button('查看凭证草稿')); assert.doesNotMatch(view.all(), /供应商应付/); assert.match(view.all(), /凭证草稿/); assert.ok(view.has('查看凭证草稿')) } finally { view.done() }
  }
  const view = page({ downloadError: { status: 0, code: 'RESPONSE_UNREADABLE' } })
  try {
    await settle(); await view.press(view.button('下载归档')); assert.deepEqual(view.saved, []); assert.match(view.all(), /响应未完整接收/)
    view.server.downloadError = null; await view.press(view.button('下载归档')); assert.equal(view.saved.length, 1)
  } finally { view.done() }
})

test('撤销前说明单号和后果，填写原因后按双版本提交并刷新单据', async () => {
  const view = page()
  try {
    await settle(); await view.press(view.button('财务撤销批准'))
    assert.match(view.all(), /PP-1/); assert.match(view.all(), /AP-1 的占用同时释放/); assert.match(view.all(), /不能恢复/)
    await view.submit(); assert.equal(view.calls.revokes.length, 0); assert.match(view.all(), /请填写/)
    view.reason(' 重复申请 '); await view.submit()
    assert.deepEqual(view.calls.revokes, [['pay', { applicationVersion: 5, requestVersion: 3, comment: '重复申请' }]])
    assert.ok(view.events.includes('changed')); assert.equal(view.calls.details, 2)
    assert.match(view.all(), /财务已撤销本次批准/); assert.equal(view.has('财务撤销批准'), false); assert.equal(view.has('下载归档'), false)
  } finally { view.done() }
})

test('服务端未确认可撤销时不显示入口，包括旧服务端、无权账号和已开始授权', async () => {
  for (const revoke of [false, undefined]) {
    const view = page({ revoke })
    try { await settle(); assert.ok(view.has('下载归档')); assert.equal(view.has('财务撤销批准'), false) } finally { view.done() }
  }
})

test('与付款授权竞争时重新读取，说明原因且不再提供撤销', async () => {
  const view = page({ revokeError: { status: 409, code: 'SUPPLIER_PAYMENT_ALREADY_AUTHORIZED' }, onRevokeError() { this.revoke = false } })
  try {
    await settle(); await view.press(view.button('财务撤销批准')); view.reason('重复申请'); await view.submit()
    assert.equal(view.calls.details, 2); assert.match(view.all(), /付款授权已经开始，不能撤销/); assert.equal(view.has('财务撤销批准'), false); assert.equal(view.has('确认撤销'), false)
  } finally { view.done() }
})

test('结果未知时锁定撤销，使用同一请求和幂等键恢复，不完整回执不算成功', async () => {
  const originalFetch = globalThis.fetch, requests = []
  const receipt = { id: 'pay', applicationId: 'app', applicationVersion: 6, requestVersion: 3, roundNo: 2, status: 'REVOKED' }
  let reply = () => Promise.reject(new TypeError('network'))
  globalThis.localStorage ??= { getItem: () => null, setItem() {}, removeItem() {} }
  globalThis.fetch = async (url, init) => { requests.push({ url: String(url), key: new Headers(init.headers).get('Idempotency-Key'), body: init.body }); return reply() }
  bindAuthenticationActor({ tenantId: 'demo', userId: 'finance', roles: ['FINANCE'] })
  const view = page({ api: { revokeProcurementPayment: originalApi.revokeProcurementPayment } })
  try {
    await settle(); await view.press(view.button('财务撤销批准')); view.reason('重复申请'); await view.submit(); await settle()
    assert.equal(writeRequests.pending().length, 1); assert.match(view.all(), /结果尚未确认/)
    await view.submit(); const sent = requests.length
    const id = writeRequests.pending()[0].id
    for (const broken of [{}, { ...receipt, status: 'APPROVED' }, { ...receipt, id: 'other' }, { ...receipt, applicationVersion: 5 }]) {
      reply = async () => new Response(JSON.stringify(broken), { status: 200, headers: { 'Content-Type': 'application/json' } })
      await assert.rejects(writeRequests.recover(id)); assert.equal(writeRequests.pending().length, 1)
    }
    reply = async () => new Response(JSON.stringify(receipt), { status: 200, headers: { 'Content-Type': 'application/json' } })
    assert.deepEqual((await writeRequests.recover(id)).result, receipt); assert.equal(writeRequests.pending().length, 0)
    assert.ok(requests.length > sent); assert.equal(new Set(requests.map(value => value.key)).size, 1); assert.equal(new Set(requests.map(value => value.body)).size, 1)
  } finally { view.done(); globalThis.fetch = originalFetch; bindAuthenticationActor(null) }
})

test('切换账号后迟到的凭证和归档不会展示或保存', async () => {
  let finish; const view = page({ api: { downloadProcurementArchive: () => new Promise(resolve => { finish = resolve }) } })
  try {
    await settle(); await view.press(view.button('下载归档')); view.props.scopeKey = 'demo:other'; await settle()
    finish(new Blob(['zip'])); await settle(); assert.deepEqual(view.saved, [])
  } finally { view.done() }
})
