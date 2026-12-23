<script setup lang="ts">
import { computed, onUnmounted, reactive, ref, watch } from 'vue'
import { api } from '../api'
import { operationsDuration } from '../approvalOperations'
import { ApprovalDiagnosisQuery, diagnosisActions, diagnosisFilter, diagnosisKinds, diagnosisReason, type DiagnosisItem } from '../approvalDiagnosis'

const props = defineProps<{ scopeKey: string; refreshVersion: number }>()
const emit = defineEmits<{ open: [applicationId: string] }>()
const query = reactive(new ApprovalDiagnosisQuery(api.approvalDiagnoses))
const filters = reactive({ kind: '', processKey: '', version: '', from: '', to: '' })
const inputError = ref('')
const time = (value: string) => new Date(value).toLocaleString('zh-CN')
const people = (item: DiagnosisItem) => item.approverCount > item.approvers.length ? `${item.approvers.join('、')} 等 ${item.approverCount} 人` : item.approvers.join('、')
// 时长以服务端核对时间为准，不受本机时钟影响。
const overdue = (item: DiagnosisItem) => item.kind === 'OVERDUE' && item.dueAt ? '，已逾期 ' + operationsDuration(Math.max(0, Math.floor((Date.parse(query.observedAt) - Date.parse(item.dueAt)) / 1000))) : ''
const emptyText = computed(() => filters.kind === 'WAITING' ? '没有处于正常等待的申请' : filters.kind ? '没有这一类申请' : '没有需要处理的申请')
function refresh() {
  inputError.value = ''
  try { void query.load(props.scopeKey, diagnosisFilter(filters.kind, filters.processKey, filters.version, filters.from, filters.to)) }
  catch (cause) { query.clear(); inputError.value = (cause as Error).message }
}
watch(filters, () => { query.clear(); inputError.value = '' }, { flush: 'sync' })
watch([() => props.scopeKey, () => props.refreshVersion], refresh, { immediate: true, flush: 'sync' })
onUnmounted(() => query.clear())
</script>

<template>
  <section class="panel diagnoses" aria-labelledby="diagnoses-title" :aria-busy="query.loading">
    <div class="diagnoses-heading"><div><h3 id="diagnoses-title">需要处理的审批</h3><p>按当前在审申请逐份核对办理人、期限和流程状态。这里只查看，处理时进入申请记录。</p></div><button type="button" class="secondary" :disabled="query.loading" @click="refresh">重新检查</button></div>
    <form class="diagnoses-filters" aria-label="诊断筛选" @submit.prevent="refresh">
      <label>类型<select v-model="filters.kind"><option value="">全部异常</option><option v-for="(label, kind) in diagnosisKinds" :key="kind" :value="kind">{{ label }}</option></select></label>
      <label>流程标识<input v-model="filters.processKey" maxlength="128" placeholder="全部流程" @input="filters.version = ''" /></label>
      <label>版本<input v-model="filters.version" inputmode="numeric" maxlength="10" :disabled="!filters.processKey.trim()" placeholder="全部" /></label>
      <label>提交日期起（UTC）<input v-model="filters.from" type="date" /></label>
      <label>提交日期止（UTC）<input v-model="filters.to" type="date" /></label>
      <button class="primary" :disabled="query.loading">检查</button>
    </form>
    <p v-if="inputError" class="diagnoses-error" role="alert">{{ inputError }}</p>
    <p v-if="query.error" class="diagnoses-error" role="alert">{{ query.error }}<button type="button" class="quiet" :disabled="query.loading" @click="query.loaded ? query.more() : refresh()">重试</button></p>
    <p v-if="query.loading && !query.loaded" class="diagnoses-help" role="status">正在核对在审申请…</p>
    <p v-else-if="!query.loaded && !query.error && !inputError" class="diagnoses-help">筛选已改变，点击“检查”读取对应范围。</p>
    <template v-if="query.loaded">
      <p v-if="!query.items.length" class="diagnoses-help" role="status">{{ query.nextCursor ? `已检查的 ${query.scanned} 份申请中${emptyText}，后面还有申请没有检查。` : `${emptyText}，共检查 ${query.scanned} 份在审申请。` }}</p>
      <ul v-else class="diagnoses-list">
        <li v-for="item in query.items" :key="item.key">
          <div>
            <p class="diagnoses-title"><span class="diagnoses-kind" :class="item.kind.toLowerCase()">{{ diagnosisKinds[item.kind] }}</span><strong>{{ item.title }}</strong><small>{{ item.businessNo }} · {{ item.processKey }} v{{ item.definitionVersion }} · 第 {{ item.roundNo }} 轮</small></p>
            <p>{{ item.nodeName ? `${item.nodeName}：` : '' }}{{ diagnosisReason(item.reason) }}</p>
            <p class="diagnoses-facts"><span>开始于 {{ time(item.since) }}</span><span v-if="item.dueAt">期限 {{ time(item.dueAt) }}{{ overdue(item) }}</span><span v-if="item.assignee">办理人 {{ item.assignee }}</span><span v-if="item.approverCount">可办理 {{ people(item) }}</span><span v-if="item.actions.length">可用处理：{{ item.actions.map(action => diagnosisActions[action] ?? action).join('、') }}</span><span v-if="item.nextUrgeAt">{{ time(item.nextUrgeAt) }} 后可再次催办</span></p>
          </div>
          <div class="diagnoses-actions"><button type="button" class="secondary" @click="emit('open', item.applicationId)">{{ item.actions.length ? '打开处理' : '查看申请' }}</button><button v-if="item.relatedApplicationId" type="button" class="quiet" @click="emit('open', item.relatedApplicationId)">查看关联申请</button></div>
        </li>
      </ul>
      <div class="diagnoses-footer"><span>已检查 {{ query.scanned }} 份在审申请，列出 {{ query.items.length }} 项 · 核对于 {{ time(query.observedAt) }}</span><button v-if="query.nextCursor" type="button" class="secondary" :disabled="query.loading" @click="query.more()">{{ query.loading ? '正在检查…' : '继续检查' }}</button></div>
    </template>
  </section>
</template>

<style scoped>
.diagnoses{padding:22px;margin-bottom:22px}.diagnoses-heading{display:flex;justify-content:space-between;gap:16px;align-items:start}.diagnoses-heading h3{margin:0 0 6px}.diagnoses-heading p,.diagnoses-help,.diagnoses-footer,.diagnoses-facts{color:var(--muted);font-size:12px;line-height:1.8}.diagnoses-heading p{margin:0}.diagnoses-heading button{white-space:nowrap}.diagnoses-filters{display:flex;flex-wrap:wrap;gap:12px;align-items:end;margin:18px 0}.diagnoses-filters label{display:grid;gap:6px;font-size:11px;color:var(--muted);min-width:120px}.diagnoses-filters input,.diagnoses-filters select{height:38px;min-width:0;max-width:100%;border:1px solid var(--line);border-radius:6px;padding:8px 10px;background:#fff;font:inherit;color:var(--ink)}.diagnoses-error{font-size:12px;line-height:1.8;color:#9b3c2f;overflow-wrap:anywhere}.diagnoses-list{list-style:none;margin:0;padding:0}.diagnoses-list li{display:flex;justify-content:space-between;gap:18px;align-items:center;padding:15px 0;border-top:1px solid var(--line);font-size:13px}.diagnoses-list li>div:first-child{min-width:0}.diagnoses-list p{margin:0 0 5px;line-height:1.7;overflow-wrap:anywhere}.diagnoses-title{display:flex;flex-wrap:wrap;gap:9px;align-items:center}.diagnoses-title small{color:var(--muted)}.diagnoses-kind{font-size:11px;padding:2px 8px;border-radius:10px;background:#f6e3df;color:#8d3528;white-space:nowrap}.diagnoses-kind.overdue,.diagnoses-kind.unverified{background:#fff3d6;color:#78622e}.diagnoses-kind.waiting{background:#e9eeec;color:#46605a}.diagnoses-facts{display:flex;flex-wrap:wrap;gap:4px 16px}.diagnoses-actions{display:grid;gap:7px;flex:none}.diagnoses-footer{display:flex;justify-content:space-between;align-items:center;gap:12px;flex-wrap:wrap;border-top:1px solid var(--line);padding-top:14px}
@media(max-width:650px){.diagnoses{padding:17px 15px}.diagnoses-heading,.diagnoses-list li{flex-direction:column;align-items:stretch}.diagnoses-filters label{width:calc(50% - 6px);min-width:0}}
</style>
