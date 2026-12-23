<script setup lang="ts">
import { computed, nextTick, onUnmounted, ref, watch } from 'vue'
import { api, writeRequests, type ApiError } from '../api'
import type { ProcurementDetail } from '../procurementPayment'
import { procurementFinanceError, validateVoucherDraft, voucherRoles, type ProcurementVoucherDraft } from '../procurementFinance'

/**
 * 采购批准后的凭证草稿、归档下载与财务撤销。
 * 撤销只在服务端确认尚无付款授权时提供；它不同于本人撤回和作废，也不涉及已付款项。
 * @author owlzhangfq@gmail.com
 */
const props = defineProps<{ detail: ProcurementDetail; scopeKey: string; revocable: boolean; locked?: boolean }>()
const emit = defineEmits<{ busy: [value: boolean]; changed: []; refresh: [message: string] }>()
const voucher = ref<ProcurementVoucherDraft | null>(null), working = ref<'VOUCHER' | 'ARCHIVE' | 'REVOKE' | null>(null)
const confirming = ref(false), comment = ref(''), error = ref(''), unconfirmed = ref(false), form = ref<HTMLFormElement | null>(null)
let epoch = 0, controller: AbortController | null = null
const urls = new Set<string>()
const revokePath = computed(() => `/procurement-payments/${encodeURIComponent(props.detail.id)}/revoke`)
const blocked = computed(() => !!props.locked || !!working.value || unconfirmed.value)
/** 结果未知时只能恢复原请求，不能换一个新请求再次撤销。 */
function syncPending() { unconfirmed.value = writeRequests.pending().some(entry => entry.path === revokePath.value) }
const unsubscribe = writeRequests.subscribe(syncPending)
function stop() { epoch++; controller?.abort(); controller = null; for (const url of urls) URL.revokeObjectURL(url); urls.clear() }
function finish() { working.value = null; emit('busy', false) }
/** 读取动作共用身份、轮次隔离和超时；迟到结果不会显示或保存。 */
async function read(kind: 'VOUCHER' | 'ARCHIVE', timeoutMs: number, operation: (signal: AbortSignal, current: () => boolean) => Promise<void>) {
  if (blocked.value) return
  const version = epoch, request = new AbortController(); controller = request
  const current = () => version === epoch
  let expired = false
  working.value = kind; error.value = ''; emit('busy', true)
  const timeout = setTimeout(() => { expired = true; request.abort() }, timeoutMs)
  try { await operation(request.signal, current) }
  catch (cause) { if (current()) error.value = expired ? '读取超时，请重试。' : procurementFinanceError(cause) }
  finally { clearTimeout(timeout); if (current()) { controller = null; finish() } }
}
function toggleVoucher() {
  if (voucher.value) { voucher.value = null; return }
  void read('VOUCHER', 12_000, async (signal, current) => {
    const result = validateVoucherDraft(await api.procurementVoucherDraft(props.detail.id, props.detail.roundNo, signal), props.detail)
    if (current()) voucher.value = result
  })
}
function download() {
  const { id, roundNo } = props.detail
  void read('ARCHIVE', 120_000, async (signal, current) => {
    const content = await api.downloadProcurementArchive(id, roundNo, signal)
    if (!current()) return
    const url = URL.createObjectURL(content); urls.add(url)
    const anchor = document.createElement('a'); anchor.href = url; anchor.download = `procurement-${id}-round-${roundNo}.zip`; anchor.click()
    setTimeout(() => { URL.revokeObjectURL(url); urls.delete(url) }, 1_000)
  })
}
function prepare() {
  if (blocked.value || !props.revocable) return
  confirming.value = true; comment.value = ''; error.value = ''
  void nextTick(() => form.value?.querySelector('textarea')?.focus())
}
async function revoke() {
  if (blocked.value || !props.revocable || !confirming.value) return
  if (!comment.value.trim() || comment.value.length > 2000) { error.value = '请填写 2000 字以内的撤销原因。'; return }
  const version = epoch, { id, applicationVersion, requestVersion } = props.detail
  working.value = 'REVOKE'; error.value = ''; emit('busy', true)
  try {
    await api.revokeProcurementPayment(id, { applicationVersion, requestVersion, comment: comment.value.trim() })
    if (version !== epoch) return
    confirming.value = false; finish(); emit('changed')
  } catch (cause) {
    if (version !== epoch) return
    error.value = procurementFinanceError(cause); finish()
    // 版本或授权状态已变化时，旧确认不再有效，由父页面重新读取。
    if ((cause as ApiError).status === 409) { confirming.value = false; emit('refresh', error.value) }
  }
}
watch(() => props.revocable, value => { if (!value && working.value !== 'REVOKE') confirming.value = false })
watch(() => JSON.stringify([props.scopeKey, props.detail.id, props.detail.roundNo, props.detail.applicationVersion, props.detail.requestVersion]), () => {
  stop(); voucher.value = null; confirming.value = false; comment.value = ''; error.value = ''; finish(); syncPending()
}, { immediate: true, flush: 'sync' })
onUnmounted(() => { stop(); unsubscribe(); emit('busy', false) })
</script>

<template>
  <section class="procurement-finance" aria-label="采购批准后的财务资料">
    <h3>凭证与归档</h3>
    <p class="finance-help">以下资料来自第 {{ detail.roundNo }} 轮已批准内容。凭证草稿供录入财务系统时核对，不代表已经入账或付款。</p>
    <p v-if="error" class="finance-error" role="alert">{{ error }}</p>
    <p v-if="unconfirmed && working !== 'REVOKE'" class="finance-error" role="alert">上次撤销的结果尚未确认，请先在未确认操作中恢复原请求。</p>
    <div class="finance-actions">
      <button type="button" class="secondary" :disabled="blocked" :aria-expanded="!!voucher" @click="toggleVoucher">{{ working === 'VOUCHER' ? '正在读取凭证草稿…' : voucher ? '收起凭证草稿' : '查看凭证草稿' }}</button>
      <button type="button" class="secondary" :disabled="blocked" @click="download">{{ working === 'ARCHIVE' ? '正在下载归档…' : '下载归档' }}</button>
      <button v-if="revocable && !confirming" type="button" class="return" :disabled="blocked" @click="prepare">财务撤销批准</button>
    </div>
    <div v-if="voucher" class="voucher">
      <p class="finance-help">{{ voucher.businessNo }} · 记账日期 {{ voucher.accountingDate }} · {{ voucher.supplierName }} · 原应付 {{ voucher.payableReference }}</p>
      <table><thead><tr><th>科目用途</th><th>借方</th><th>贷方</th><th>来源凭据</th></tr></thead>
        <tbody><tr v-for="line in voucher.lines" :key="line.lineNo"><td>{{ voucherRoles[line.role] ?? line.role }}</td><td>{{ line.side === 'DEBIT' ? `${line.currency} ${line.amount}` : '' }}</td><td>{{ line.side === 'CREDIT' ? `${line.currency} ${line.amount}` : '' }}</td><td>{{ line.sourceReference ?? '未提供' }}</td></tr></tbody></table>
      <p class="finance-help digest">依据摘要 {{ voucher.basisDigest }}</p>
    </div>
    <form v-if="confirming" ref="form" class="revoke-confirm" @submit.prevent="revoke">
      <h4>撤销已批准的采购付款 {{ detail.businessNo }}</h4>
      <p>撤销后这张申请结束，不能再授权付款，原应付 {{ detail.content.payableReference }} 的占用同时释放，可以重新申请。批准记录和审批意见保留。撤销不能恢复。</p>
      <label>撤销原因<textarea v-model="comment" rows="3" maxlength="2000" required :disabled="blocked" /></label>
      <div class="finance-actions"><button type="button" class="secondary" :disabled="!!working" @click="confirming = false">返回核对</button><button class="return" :disabled="blocked">{{ working === 'REVOKE' ? '正在撤销…' : '确认撤销' }}</button></div>
    </form>
  </section>
</template>

<style scoped>
.procurement-finance{margin-top:24px;padding-top:20px;border-top:1px solid var(--line)}.procurement-finance h3{font-size:15px;margin:0 0 8px}.finance-help{font-size:12px;line-height:1.8;color:var(--muted)}.finance-error{font-size:12px;line-height:1.8;color:var(--red)}.finance-actions{display:flex;flex-wrap:wrap;gap:10px;margin:12px 0}.voucher{overflow-x:auto}.voucher table{width:100%;border-collapse:collapse;font-size:12px}.voucher th,.voucher td{text-align:left;padding:8px;border-bottom:1px solid var(--line)}.digest{overflow-wrap:anywhere}.revoke-confirm{border:1px solid var(--line);border-radius:8px;padding:14px 16px}.revoke-confirm h4{margin:0 0 8px;font-size:13px}.revoke-confirm p,.revoke-confirm label{font-size:12px;line-height:1.8}.revoke-confirm textarea{width:100%}
</style>
