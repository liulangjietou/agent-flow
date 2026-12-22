<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { api, type ApiError } from '../api'
import { proxyLocalTime, proxyPeriodError, proxyStatuses, type ApprovalProxyView, type MyProxyOptions } from '../approvalProxies'

/** 审批人为自己设置休假代理，并查看与自己有关的授权。@author owlzhangfq@gmail.com */
const props = defineProps<{ scopeKey: string; refreshVersion: number; locked: boolean }>()
const rows = ref<ApprovalProxyView[]>([]), nextId = ref<string | null>(null), canCreate = ref(false), personId = ref<string | null>(null)
const options = ref<MyProxyOptions>({ people: [], processes: [] })
const loading = ref(false), loaded = ref(false), optionsLoading = ref(false), sending = ref(false)
const error = ref(''), optionsError = ref(''), writeError = ref(''), notice = ref('')
const empty = () => ({ personText: '', processText: '', definitionId: '', allVersions: true, substituteId: '', startsLocal: '', endsLocal: '', reason: '' })
const form = reactive(empty())
const revoking = ref(''), revokeReason = ref('')
let generation = 0, optionGeneration = 0, active: AbortController | null = null, optionActive: AbortController | null = null
const zone = Intl.DateTimeFormat().resolvedOptions().timeZone
const time = (value: string) => new Date(value).toLocaleString('zh-CN', { hour12: false })
const blocked = computed(() => props.locked || sending.value)
const inputError = computed(() => {
  if (!options.value.processes.some(item => item.definitionId === form.definitionId)) return '请选择流程。'
  if (!options.value.people.some(item => item.id === form.substituteId)) return '请选择代理人。'
  if (!form.reason.trim()) return '请填写代理原因。'
  return proxyPeriodError(form.startsLocal, form.endsLocal)
})
async function load(more = false) {
  if (!props.scopeKey || more && (loading.value || !nextId.value)) return
  active?.abort()
  const request = ++generation, controller = new AbortController()
  active = controller; loading.value = true; error.value = ''
  try {
    const page = await api.myApprovalProxies(more ? nextId.value! : undefined, controller.signal)
    if (request !== generation) return
    rows.value = more ? [...rows.value, ...page.items] : page.items
    nextId.value = page.nextAfterId; canCreate.value = page.canCreate; personId.value = page.personId; loaded.value = true
  } catch (cause) { if (request === generation) error.value = (cause as ApiError)?.message ?? '代理记录读取失败，请重试。' }
  finally { if (request === generation) loading.value = false }
}
/** 搜索只替换可选项；已选对象不在新结果里时清空，避免提交页面上看不到的人。 */
async function search() {
  optionActive?.abort()
  const request = ++optionGeneration, controller = new AbortController()
  optionActive = controller; optionsLoading.value = true; optionsError.value = ''
  try {
    const value = await api.myApprovalProxyOptions(form.personText.trim(), form.processText.trim(), controller.signal)
    if (request !== optionGeneration) return
    options.value = value
    if (!value.people.some(item => item.id === form.substituteId)) form.substituteId = ''
    if (!value.processes.some(item => item.definitionId === form.definitionId)) form.definitionId = ''
  } catch (cause) { if (request === optionGeneration) optionsError.value = (cause as ApiError)?.message ?? '可选人员和流程读取失败，请重试。' }
  finally { if (request === optionGeneration) optionsLoading.value = false }
}
async function submit(action: () => Promise<unknown>, done: string, reset: () => void) {
  const request = props.scopeKey
  sending.value = true; writeError.value = ''; notice.value = ''
  try {
    await action()
    if (request !== props.scopeKey) return
    reset(); notice.value = done; await load()
  } catch (cause) { if (request === props.scopeKey) writeError.value = (cause as ApiError)?.message ?? '操作没有完成，请刷新后核对。' }
  finally { if (request === props.scopeKey) sending.value = false }
}
async function create() {
  if (blocked.value || inputError.value) return
  await submit(() => api.createMyApprovalProxy({ definitionId: form.definitionId, scope: form.allVersions ? 'PROCESS' : 'VERSION', substituteId: form.substituteId,
    startsAt: proxyLocalTime(form.startsLocal)!, endsAt: proxyLocalTime(form.endsLocal)!, reason: form.reason.trim() }),
  '代理已设置。', () => Object.assign(form, { definitionId: '', substituteId: '', startsLocal: '', endsLocal: '', reason: '' }))
}
const mine = (row: ApprovalProxyView) => row.proxy.principalId === personId.value
const revocable = (row: ApprovalProxyView) => mine(row) && (row.status === 'ACTIVE' || row.status === 'SCHEDULED')
async function revoke(row: ApprovalProxyView) {
  if (blocked.value || !revokeReason.value.trim()) return
  await submit(() => api.revokeMyApprovalProxy(row.proxy.id, { expectedRevision: row.proxy.revision, reason: revokeReason.value.trim() }),
    '代理已撤销，代理人不能再办理你的待办。', () => { revoking.value = ''; revokeReason.value = '' })
}
watch(canCreate, value => { if (value) void search() })
watch(() => props.scopeKey, () => {
  generation++; optionGeneration++; active?.abort(); optionActive?.abort()
  rows.value = []; nextId.value = null; canCreate.value = false; personId.value = null; loaded.value = false; sending.value = false
  options.value = { people: [], processes: [] }; Object.assign(form, empty()); revoking.value = ''; revokeReason.value = ''
  error.value = ''; optionsError.value = ''; writeError.value = ''; notice.value = ''
  void load()
}, { immediate: true, flush: 'sync' })
watch(() => props.refreshVersion, () => { if (!sending.value) void load() })
onBeforeUnmount(() => { generation++; optionGeneration++; active?.abort(); optionActive?.abort() })
</script>

<template>
  <section class="content my-proxies" aria-label="我的代理">
    <div class="page-heading"><div><small class="eyebrow">个人工作</small><h1>我的代理</h1><p>休假或外出时，指定同事代为审批你的待办。到期自动停止，也可以随时撤销。</p></div><button class="secondary" :disabled="loading || sending" @click="load()">刷新</button></div>
    <p v-if="loaded && !canCreate" class="proxy-help">{{ personId ? '当前不能自助设置代理，请联系管理员。' : '你还没有组织人员档案，请联系管理员。' }}</p>
    <form v-if="canCreate" class="panel proxy-form" @submit.prevent="create">
      <h2>设置代理</h2>
      <fieldset :disabled="blocked">
        <div class="proxy-search"><label>查找流程<input v-model="form.processText" maxlength="100" placeholder="流程名称或标识" @keydown.enter.prevent="search" /></label><label>查找同事<input v-model="form.personText" maxlength="100" placeholder="姓名" @keydown.enter.prevent="search" /></label><button type="button" class="secondary" :disabled="optionsLoading" @click="search">{{ optionsLoading ? '正在查找…' : '查找' }}</button></div>
        <p v-if="optionsError" class="proxy-error" role="alert">{{ optionsError }}</p>
        <div class="proxy-pair"><label>流程<select v-model="form.definitionId" required><option value="">请选择</option><option v-for="item in options.processes" :key="item.definitionId" :value="item.definitionId">{{ item.name }} · {{ item.key }}</option></select></label><label>代理人<select v-model="form.substituteId" required><option value="">请选择</option><option v-for="item in options.people" :key="item.id" :value="item.id">{{ item.displayName }}</option></select></label></div>
        <label class="proxy-check"><input v-model="form.allVersions" type="checkbox" />覆盖这个流程的全部版本（包括以后发布的版本）</label>
        <div class="proxy-pair"><label>开始时间<input v-model="form.startsLocal" type="datetime-local" step="60" required /></label><label>结束时间<input v-model="form.endsLocal" type="datetime-local" step="60" required /></label></div>
        <label>原因<input v-model="form.reason" maxlength="1000" required placeholder="例如：年假" /></label>
        <p class="proxy-help">时间按 {{ zone }}。代理人仍受职责分离和会签独立性约束，办理记录会注明代你审批。</p>
        <button class="primary" :disabled="!!inputError">{{ sending ? '正在保存…' : '设置代理' }}</button><span v-if="inputError" class="proxy-help"> {{ inputError }}</span>
      </fieldset>
    </form>
    <p v-if="writeError" class="proxy-error" role="alert">{{ writeError }}</p><p v-if="notice" class="proxy-help" role="status">{{ notice }}</p>
    <section class="panel" aria-label="与我有关的代理">
      <h2>与我有关的代理</h2>
      <p v-if="loading && !loaded" role="status" class="proxy-help">正在读取…</p>
      <p v-if="error" class="proxy-error" role="alert">{{ error }}</p>
      <p v-if="loaded && !rows.length" class="proxy-help">暂无代理记录。</p>
      <article v-for="row in rows" :key="row.proxy.id">
        <div class="proxy-row"><strong>{{ mine(row) ? `由 ${row.substitute.displayName} 代我审批` : `我代 ${row.principal.displayName} 审批` }}</strong><span>{{ proxyStatuses[row.status] }}</span></div>
        <p>{{ row.definitionName }} · {{ row.proxy.scope === 'PROCESS' ? '全部版本' : `仅 v${row.definitionVersion}` }}</p>
        <p class="proxy-help">{{ time(row.proxy.startsAt) }} 至 {{ time(row.proxy.endsAt) }} · {{ row.proxy.reason }}</p>
        <button v-if="revocable(row) && revoking !== row.proxy.id" type="button" class="secondary" :disabled="blocked" @click="revoking = row.proxy.id; revokeReason = ''">撤销</button>
        <form v-if="revoking === row.proxy.id" class="proxy-search" @submit.prevent="revoke(row)"><label>撤销原因<input v-model="revokeReason" maxlength="1000" required :disabled="blocked" /></label><button type="button" class="secondary" :disabled="blocked" @click="revoking = ''">取消</button><button class="return" :disabled="blocked || !revokeReason.trim()">确认撤销</button></form>
      </article>
      <button v-if="nextId" class="secondary" :disabled="loading" @click="load(true)">加载更多</button>
    </section>
  </section>
</template>

<style scoped>
.my-proxies{font-size:13px;line-height:1.75}.my-proxies .panel{padding:22px;margin:18px 0}.my-proxies h2{font-size:18px;margin:0 0 12px}.my-proxies fieldset{border:0;padding:0;margin:0;min-width:0;display:grid;gap:14px;justify-items:start}.my-proxies label{display:grid;gap:7px;font-size:12px;min-width:0;width:100%}.my-proxies input:not([type=checkbox]),.my-proxies select{width:100%;box-sizing:border-box}.proxy-pair{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:14px;width:100%}.proxy-search{display:flex;flex-wrap:wrap;gap:12px;align-items:end;width:100%}.proxy-search label{flex:1 1 180px}.my-proxies .proxy-check{display:flex;align-items:center;gap:8px}.my-proxies article{padding:14px 0;border-bottom:1px solid var(--line);overflow-wrap:anywhere}.my-proxies article p{margin:6px 0}.proxy-row{display:flex;flex-wrap:wrap;justify-content:space-between;gap:12px}.proxy-help{font-size:12px;color:var(--muted)}.proxy-error{font-size:12px;color:var(--red)}@media(max-width:620px){.proxy-pair{grid-template-columns:minmax(0,1fr)}}
</style>
