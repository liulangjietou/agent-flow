<script setup lang="ts">
import { computed, onUnmounted, reactive, ref, watch } from 'vue'
import FormFields from './FormFields.vue'
import { api, type ApiError } from '../api'
import { changedAfterLastSave, changeNodes, cleared, fieldEvolution, linked, type CurrentContent, type FieldStep } from '../fieldEvolution'
import { RoundComparisonQuery } from '../roundComparison'
import { readFieldChanges, type TaskFieldChange } from '../taskFields'

/** 审批人填写或修改过的字段；没有修改时不占位置。@author owlzhangfq@gmail.com */
const props = defineProps<{ applicationId: string; scopeKey: string; version: number; current?: CurrentContent | null }>()
const changes = ref<TaskFieldChange[]>([]), error = ref('')
const round = ref(''), node = ref(''), view = ref('SAVES')
const submissions = reactive(new RoundComparisonQuery(api.applicationRounds))
const roundNumbers = computed(() => [...new Set(changes.value.map(change => change.roundNo))])
const nodes = computed(() => changeNodes(changes.value))
const shown = computed(() => changes.value.filter(change => (!round.value || String(change.roundNo) === round.value) && (!node.value || change.nodeId === node.value)))
const evolution = computed(() => fieldEvolution(shown.value, submissions.rounds ?? [], props.current ?? null))
const revised = computed(() => changedAfterLastSave(changes.value[changes.value.length - 1], props.current ?? null))
const time = (value: string) => new Date(value).toLocaleString('zh-CN')
const notes = (change: TaskFieldChange, match: (change: TaskFieldChange, key: string) => boolean) => change.formSchema.fields.filter(field => match(change, field.key)).map(field => field.label).join('、')
const source = (step: FieldStep) => step.kind === 'SUBMITTED' ? '申请人提交原文' : step.kind === 'RESUBMITTED' ? `第 ${step.roundNo} 轮重新提交` : step.kind === 'CURRENT' ? '当前内容' : `${step.nodeName ?? '审批节点'}保存`
let generation = 0, loadedFor = '', controller: AbortController | null = null
async function load() {
  const current = ++generation
  controller?.abort(); controller = new AbortController()
  // 同一申请因保存而重读时保留已展开的记录；换申请或换账号必须立即清除。
  const target = JSON.stringify([props.scopeKey, props.applicationId])
  if (loadedFor !== target) { changes.value = []; round.value = ''; node.value = ''; view.value = 'SAVES'; loadedFor = target }
  submissions.clear(); error.value = ''
  if (view.value === 'FIELDS') loadSubmissions()
  try {
    const value = readFieldChanges(await api.fieldChanges(props.applicationId, controller.signal))
    if (current !== generation) return
    changes.value = value
    if (!roundNumbers.value.some(item => String(item) === round.value)) round.value = ''
    if (!nodes.value.some(item => item.id === node.value)) node.value = ''
  } catch (cause) { if (current === generation) error.value = (cause as ApiError)?.message ?? '修改记录读取失败，请重试。' }
}
/** 提交原文只在需要对照时读取。 */
function loadSubmissions() { void submissions.load(props.scopeKey, props.applicationId) }
watch(view, value => { if (value === 'FIELDS' && !submissions.rounds) loadSubmissions() }, { flush: 'sync' })
watch([() => props.scopeKey, () => props.applicationId, () => props.version], () => void load(), { immediate: true, flush: 'sync' })
onUnmounted(() => { generation++; controller?.abort(); submissions.clear() })
</script>

<template>
  <div v-if="error" role="alert" class="changes-error"><p>审批修改记录：{{ error }}</p><button type="button" class="secondary" @click="load">重新读取</button></div>
  <details v-if="changes.length" class="field-changes">
    <summary>审批中修改过 {{ changes.length }} 次内容</summary>
    <p>提交轮次保留申请人提交的原文，以下为审批人填写前后的内容。{{ revised ? '最后一次保存之后，申请内容又有修改，请以当前内容为准。' : '' }}</p>
    <div class="changes-filters">
      <label v-if="roundNumbers.length > 1">轮次<select :value="round" @change="round = ($event.target as HTMLSelectElement).value"><option value="">全部轮次</option><option v-for="item in roundNumbers" :key="item" :value="String(item)">第 {{ item }} 轮</option></select></label>
      <label v-if="nodes.length > 1">节点<select :value="node" @change="node = ($event.target as HTMLSelectElement).value"><option value="">全部节点</option><option v-for="item in nodes" :key="item.id" :value="item.id">{{ item.name }}</option></select></label>
      <div role="group" aria-label="查看方式"><button type="button" class="secondary" :aria-pressed="view === 'SAVES'" @click="view = 'SAVES'">按保存记录</button><button type="button" class="secondary" :aria-pressed="view === 'FIELDS'" @click="view = 'FIELDS'">按字段对照</button></div>
    </div>
    <p v-if="!shown.length" role="status">所选轮次和节点没有可查看的修改。</p>
    <template v-if="view === 'SAVES'">
      <article v-for="change in shown" :key="change.id">
        <h5>{{ change.actor }} · {{ change.nodeName ?? '审批节点' }} · 第 {{ change.roundNo }} 轮 · <time :datetime="change.changedAt">{{ time(change.changedAt) }}</time></h5>
        <p v-if="notes(change, cleared)">清空了：{{ notes(change, cleared) }}</p>
        <p v-if="notes(change, linked)">随填写自动计算：{{ notes(change, linked) }}</p>
        <div><section aria-label="修改前"><strong>修改前</strong><FormFields :schema="change.formSchema" :model-value="change.before" readonly /></section><section aria-label="修改后"><strong>修改后</strong><FormFields :schema="change.formSchema" :model-value="change.after" readonly /></section></div>
      </article>
    </template>
    <template v-else>
      <p v-if="submissions.loading" role="status">正在读取提交原文…</p>
      <div v-else-if="submissions.error" role="alert" class="changes-error"><p>提交原文：{{ submissions.error }}</p><button type="button" class="secondary" @click="loadSubmissions">重新读取</button></div>
      <p v-if="node">已按节点筛选，其他节点的保存没有列出。</p>
      <article v-for="row in evolution" :key="`${row.roundNo}:${row.key}`" :aria-label="`第 ${row.roundNo} 轮 ${row.label}`">
        <h5>第 {{ row.roundNo }} 轮 · {{ row.label }}</h5>
        <ol class="field-steps"><li v-for="(step, index) in row.steps" :key="index" :class="step.kind.toLowerCase()">
          <span>{{ source(step) }}<template v-if="step.actor"> · {{ step.actor }}</template><template v-if="step.at"> · <time :datetime="step.at">{{ time(step.at) }}</time></template></span>
          <pre>{{ step.text }}</pre><small v-if="step.cleared || step.linked">{{ step.cleared ? '已清空' : '' }}{{ step.cleared && step.linked ? '，' : '' }}{{ step.linked ? '自动计算' : '' }}</small>
        </li></ol>
      </article>
    </template>
  </details>
</template>

<style scoped>
.field-changes{border:1px solid var(--line);border-radius:8px;padding:12px 16px;margin:18px 0;font-size:12px}.field-changes summary{cursor:pointer}.field-changes p{color:var(--muted);line-height:1.8}article{border-top:1px solid var(--line);padding:12px 0}article h5{margin:0 0 10px;font-size:12px}article>div{display:grid;grid-template-columns:1fr 1fr;gap:16px}.changes-error{color:var(--red);font-size:12px;margin:12px 0}
.changes-filters{display:flex;flex-wrap:wrap;gap:12px;align-items:end;margin-bottom:12px}.changes-filters label{display:grid;gap:5px}.changes-filters [role=group]{display:flex;gap:6px}.changes-filters button[aria-pressed=true]{border-color:var(--teal);font-weight:600}
.field-steps{list-style:none;padding:0;margin:8px 0;display:grid;gap:8px}.field-steps li{display:grid;grid-template-columns:minmax(180px,1fr) 2fr auto;gap:10px;align-items:start;border-left:2px solid var(--line);padding:2px 0 2px 12px}.field-steps span,.field-steps small{color:var(--muted)}.field-steps pre{margin:0;white-space:pre-wrap;overflow-wrap:anywhere;font:inherit}.field-steps .current{font-weight:600}
@media(max-width:650px){.field-steps li{grid-template-columns:1fr;gap:3px}}@media(max-width:650px){article>div{grid-template-columns:1fr}}
</style>
