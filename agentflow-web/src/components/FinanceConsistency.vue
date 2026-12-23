<script setup lang="ts">
import { computed, onUnmounted, reactive, ref, watch } from 'vue'
import { api } from '../api'
import { operationsDuration } from '../approvalOperations'
import { defaultFinancialFilter, financialFilter } from '../expenseFinancialReporting'
import { FinanceConsistencyQuery, consistencyKinds, consistencySources, consistencyText, type ConsistencyKind } from '../financeConsistency'

const props = defineProps<{ scopeKey: string; refreshVersion: number }>()
const emit = defineEmits<{ open: [applicationId: string] }>()
const query = reactive(new FinanceConsistencyQuery(api.financeConsistency))
const filters = reactive(defaultFinancialFilter()), kind = ref<ConsistencyKind | ''>(''), inputError = ref('')
const time = (value: string) => new Date(value).toLocaleString('zh-CN')
const counts = computed(() => (Object.keys(consistencyKinds) as ConsistencyKind[]).map(value => ({ kind: value, count: query.result?.items.filter(item => item.kind === value).length ?? 0 })))
// 默认只看需要关注的结论，正常过程可以按类型查看。
const shown = computed(() => query.result?.items.filter(item => kind.value ? item.kind === kind.value : item.overdue || !['PROCESSING', 'WAITING_AUTHORIZATION'].includes(item.kind)) ?? [])
function refresh() {
  inputError.value = ''; kind.value = ''
  try { void query.load(props.scopeKey, financialFilter(filters)) }
  catch (cause) { query.clear(); inputError.value = (cause as Error).message }
}
watch(filters, () => { query.clear(); inputError.value = '' }, { flush: 'sync' })
watch(() => props.scopeKey, () => query.clear(), { flush: 'sync' })
watch(() => props.refreshVersion, () => { if (query.result || query.error) refresh() }, { flush: 'sync' })
onUnmounted(() => query.clear())
</script>

<template>
  <section class="panel consistency" aria-labelledby="consistency-title" :aria-busy="query.loading">
    <h3 id="consistency-title">单据与付款一致性</h3>
    <p class="consistency-help">核对审批结论、应付占用和付款进展是否一致。只列出你能完整读取的单据，检查不会释放占用、付款或重新查询外部系统。</p>
    <form class="consistency-filters" aria-label="一致性检查范围" @submit.prevent="refresh">
      <label>提交开始日期（UTC）<input v-model="filters.from" type="date" required /></label>
      <label>提交结束日期（UTC）<input v-model="filters.to" type="date" required /></label>
      <button class="primary" :disabled="query.loading">{{ query.loading ? '检查中…' : '检查' }}</button>
    </form>
    <p v-if="inputError || query.error" class="consistency-error" role="alert">{{ inputError || query.error }}</p>
    <template v-if="query.result">
      <p v-if="query.result.incomplete" class="consistency-error" role="alert">有单据的数据无法读取，没有列在下面。请联系管理员查看服务日志。</p>
      <div class="consistency-kinds" role="group" aria-label="按结论筛选"><button type="button" class="secondary" :aria-pressed="!kind" @click="kind = ''">需要关注</button><button v-for="entry in counts" :key="entry.kind" type="button" class="secondary" :aria-pressed="kind === entry.kind" @click="kind = entry.kind">{{ consistencyKinds[entry.kind] }} {{ entry.count }}</button></div>
      <p v-if="!shown.length" class="consistency-help" role="status">{{ kind ? `没有“${consistencyKinds[kind]}”的单据。` : '没有需要关注的单据。' }}</p>
      <ul v-else class="consistency-list">
        <li v-for="item in shown" :key="item.key" :class="item.kind.toLowerCase()">
          <div>
            <p><strong>{{ item.title }}</strong><small>{{ consistencySources[item.source] }} · {{ item.businessNo }}{{ item.roundNo ? ` · 第 ${item.roundNo} 轮` : '' }}</small></p>
            <dl><div><dt>结论</dt><dd>{{ consistencyKinds[item.kind] }}</dd></div><div><dt>预期</dt><dd>{{ consistencyText(item).expected }}</dd></div><div><dt>实际</dt><dd>{{ consistencyText(item).observed }}</dd></div><div><dt>建议</dt><dd>{{ consistencyText(item).advice }}</dd></div><div v-if="item.operationId"><dt>原编号</dt><dd class="consistency-id">{{ item.operationId }}</dd></div><div v-if="item.since"><dt>开始于</dt><dd>{{ time(item.since) }}<template v-if="item.overdue">，已超过 {{ operationsDuration(query.result.attentionAfterSeconds) }}提醒时限</template></dd></div></dl>
          </div>
          <button type="button" class="secondary" @click="emit('open', item.applicationId)">打开原单据</button>
        </li>
      </ul>
      <p class="consistency-help">核对于 {{ time(query.result.observedAt) }}</p>
    </template>
  </section>
</template>

<style scoped>
.consistency{padding:22px;margin-top:22px}.consistency h3{margin:0 0 6px}.consistency-help{color:var(--muted);font-size:12px;line-height:1.8;margin:0 0 14px}.consistency-filters,.consistency-kinds{display:flex;flex-wrap:wrap;gap:12px;align-items:end;margin-bottom:16px}.consistency-filters label{display:grid;gap:6px;font-size:12px}.consistency-kinds{gap:8px}.consistency-kinds button{font-size:12px;padding:6px 11px}.consistency-kinds button[aria-pressed=true]{border-color:var(--ink);font-weight:600}.consistency-error{color:#a8402f;font-size:12px;line-height:1.8}.consistency-list{list-style:none;margin:0 0 14px;padding:0;display:grid;gap:10px}.consistency-list li{display:flex;justify-content:space-between;align-items:start;gap:18px;padding:15px 16px;border:1px solid var(--line);border-left:3px solid #7b8a86;border-radius:8px}.consistency-list li>div{min-width:0}.consistency-list li.mismatch{border-left-color:#a8402f}.consistency-list li.unknown_result,.consistency-list li.action_required{border-left-color:#b38435}.consistency-list p{margin:0 0 8px;overflow-wrap:anywhere}.consistency-list small{display:block;color:var(--muted);margin-top:3px}.consistency-list dl{margin:0;display:grid;gap:5px;font-size:12px;line-height:1.7}.consistency-list dl div{display:flex;gap:12px}.consistency-list dt{flex:0 0 44px;color:var(--muted)}.consistency-list dd{margin:0;min-width:0;overflow-wrap:anywhere}.consistency-id{font-family:ui-monospace,monospace;font-size:11px}.consistency-list button{flex:none}
@media(max-width:650px){.consistency{padding:17px 15px}.consistency-list li{flex-direction:column;align-items:stretch}}
</style>
