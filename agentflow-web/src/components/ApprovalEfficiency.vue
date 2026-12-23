<script setup lang="ts">
import { computed, onUnmounted, reactive, ref, watch } from 'vue'
import { api } from '../api'
import { operationsDuration, type OperationsFilter } from '../approvalOperations'
import { ApprovalEfficiencyQuery, type EfficiencyRounds } from '../approvalEfficiency'

const props = defineProps<{ scopeKey: string; filter: OperationsFilter }>()
const emit = defineEmits<{ open: [applicationId: string] }>()
const query = reactive(new ApprovalEfficiencyQuery(api.approvalEfficiency, api.approvalWaiting))
const group = ref<'versions' | 'organizations' | 'roundNumbers'>('versions')
const groups = { versions: '流程版本', organizations: '提交时组织', roundNumbers: '第几轮提交' }
const number = (value: number) => new Intl.NumberFormat('zh-CN').format(value)
const time = (value: string) => new Date(value).toLocaleString('zh-CN')
const others = (parts: [string, number][]) => parts.filter(([, value]) => value > 0).map(([label, value]) => `${label} ${number(value)}`).join('，') || '无'
const roundOthers = (span: EfficiencyRounds) => others([['退回', span.returned], ['驳回', span.rejected], ['撤回或终止', span.terminated], ['在审', span.inApproval], ['时间异常', span.invalidTiming]])
const rows = computed(() => {
  const report = query.report
  if (!report) return []
  if (group.value === 'versions') return report.versions.map(row => ({ name: `${row.processKey} / v${row.definitionVersion}`, span: row.span }))
  if (group.value === 'organizations') return report.organizations.map(row => ({ name: [row.legalEntityName, row.departmentName].filter(Boolean).join(' / ') || '提交时未记录组织', span: row.span }))
  return report.roundNumbers.map(row => ({ name: `第 ${row.roundNo} 轮${row.andAbove ? '及以后' : ''}`, span: row.span }))
})
const truncated = computed(() => group.value === 'versions' ? query.report?.moreVersions : group.value === 'organizations' && query.report?.moreOrganizations)
function refresh() { void query.load(props.scopeKey, props.filter) }
watch([() => props.scopeKey, () => props.filter], refresh, { immediate: true, flush: 'sync' })
onUnmounted(() => query.clear())
</script>

<template>
  <section class="panel efficiency" aria-labelledby="efficiency-title" :aria-busy="query.loading">
    <div class="efficiency-heading"><div><h3 id="efficiency-title">耗时与积压分析</h3><p>P50 是一半样本不超过的时长，P90 是九成样本不超过的时长。时长包含夜间、周末和节假日。</p></div><button type="button" class="secondary" :disabled="query.loading" @click="refresh">重新统计</button></div>
    <p v-if="query.loading" class="efficiency-help" role="status">正在统计耗时与积压…</p>
    <p v-else-if="query.error" class="efficiency-error" role="alert">{{ query.error }}<button type="button" class="quiet" @click="refresh">重试</button></p>
    <template v-if="query.report">
      <p class="efficiency-help">统计于 {{ time(query.report.generatedAt) }}。完成耗时取 {{ query.report.from }} 至 {{ query.report.to }}（UTC）提交的 {{ number(query.report.total.rounds) }} 轮，其中 {{ number(query.report.total.samples) }} 轮已批准，用于计算时长；其余：{{ roundOthers(query.report.total) }}。</p>
      <p v-if="query.report.unverifiedRounds" class="efficiency-warning">有 {{ number(query.report.unverifiedRounds) }} 轮对不上流程历史，没有计入节点统计。</p>
      <p v-if="query.report.unrecordedHistoricalRounds" class="efficiency-warning">有 {{ number(query.report.unrecordedHistoricalRounds) }} 个历史轮次没有提交快照，没有计入任何耗时和积压。</p>
      <div class="efficiency-heading"><h4>整轮耗时</h4><div class="efficiency-tabs" role="group" aria-label="分组方式"><button v-for="(label, key) in groups" :key="key" type="button" :class="{ active: group === key }" :aria-pressed="group === key" @click="group = key">{{ label }}</button></div></div>
      <div v-if="rows.length" class="efficiency-scroll"><table><thead><tr><th scope="col">{{ groups[group] }}</th><th scope="col">轮次</th><th scope="col">已批准样本</th><th scope="col">P50</th><th scope="col">P90</th><th scope="col">未计入时长</th></tr></thead><tbody><tr v-for="(row, index) in rows" :key="group + index"><th scope="row">{{ row.name }}</th><td>{{ number(row.span.rounds) }}</td><td>{{ number(row.span.samples) }}</td><td>{{ operationsDuration(row.span.p50Seconds) }}</td><td>{{ operationsDuration(row.span.p90Seconds) }}</td><td>{{ roundOthers(row.span) }}</td></tr></tbody></table></div>
      <p v-else class="efficiency-help">该日期范围内没有提交轮次。</p>
      <p v-if="truncated" class="efficiency-help">只列出提交最多的 50 项。</p>

      <h4>节点耗时</h4>
      <p class="efficiency-help">从节点开始办理算到得出结论。会签按第一人开始到最后得出结论计一次，不累加每个人的时间；退回后再次办理另计一次。</p>
      <div v-if="query.report.nodes.length" class="efficiency-scroll"><table><thead><tr><th scope="col">节点</th><th scope="col">办理次数</th><th scope="col">完成样本</th><th scope="col">P50</th><th scope="col">P90</th><th scope="col">未计入时长</th></tr></thead><tbody><tr v-for="node in query.report.nodes" :key="`${node.processKey}:${node.definitionVersion}:${node.nodeId}`"><th scope="row">{{ node.nodeName || node.nodeId || '未记录节点' }}<small>{{ node.processKey }} / v{{ node.definitionVersion }}</small></th><td>{{ number(node.visits) }}<small v-if="node.repeatVisits">含重新办理 {{ number(node.repeatVisits) }} 次</small></td><td>{{ number(node.samples) }}</td><td>{{ operationsDuration(node.p50Seconds) }}</td><td>{{ operationsDuration(node.p90Seconds) }}</td><td>{{ others([['未完成', node.unfinished], ['中途终止', node.terminated], ['缺少办理记录', node.unrecorded], ['时间异常', node.invalidTiming]]) }}</td></tr></tbody></table></div>
      <p v-else class="efficiency-help">这些轮次没有可核对的节点记录。</p>
      <p v-if="query.report.moreNodes" class="efficiency-help">只列出 P90 最长的 50 个节点。</p>

      <h4>当前积压</h4>
      <p class="efficiency-help">{{ number(query.report.backlog.approvals) }} 处节点审批正在等待，共 {{ number(query.report.backlog.tasks) }} 项待办<template v-if="query.report.backlog.pausedApprovals">；另有 {{ number(query.report.backlog.pausedApprovals) }} 处已暂停，不计等待时长</template>。不受提交日期限制，等待时长算到统计时刻，不与已完成的耗时合并。</p>
      <div v-if="query.report.backlog.nodes.length" class="efficiency-scroll"><table><thead><tr><th scope="col">节点</th><th scope="col">等待申请</th><th scope="col">待办</th><th scope="col">已等待 P50</th><th scope="col">已等待 P90</th><th scope="col">最长等待</th><th scope="col"><span class="efficiency-hidden">明细</span></th></tr></thead><tbody><tr v-for="node in query.report.backlog.nodes" :key="`${node.processKey}:${node.definitionVersion}:${node.nodeId}`"><th scope="row">{{ node.nodeName || node.nodeId }}<small>{{ node.processKey }} / v{{ node.definitionVersion }}</small></th><td>{{ number(node.approvals) }}</td><td>{{ number(node.tasks) }}</td><td>{{ operationsDuration(node.p50Seconds) }}</td><td>{{ operationsDuration(node.p90Seconds) }}</td><td>{{ operationsDuration(node.oldestSeconds) }}</td><td><button type="button" class="quiet" :aria-expanded="query.node === node" @click="query.node === node ? query.close() : query.open(node)">{{ query.node === node ? '收起' : '查看申请' }}</button></td></tr></tbody></table></div>
      <p v-if="query.report.backlog.moreNodes" class="efficiency-help">只列出等待最久的 50 个节点。</p>
      <div v-if="query.node" class="efficiency-waiting" aria-live="polite">
        <h5>{{ query.node.nodeName || query.node.nodeId }}：等待中的申请</h5>
        <ul v-if="query.items.length"><li v-for="item in query.items" :key="item.applicationId"><div><strong>{{ item.title }}</strong><small>{{ item.businessNo }} · 第 {{ item.roundNo }} 轮 · {{ time(item.startedAt) }} 开始 · {{ number(item.openTasks) }} 项待办</small></div><span>{{ operationsDuration(item.waitingSeconds) }}</span><button type="button" class="secondary" @click="emit('open', item.applicationId)">查看申请</button></li></ul>
        <p v-else-if="query.waitingLoaded" class="efficiency-help">这些申请已经办理完，请重新统计。</p>
        <p v-if="query.waitingLoading" class="efficiency-help" role="status">正在读取申请…</p>
        <p v-else-if="query.waitingError" class="efficiency-error" role="alert">{{ query.waitingError }}<button type="button" class="quiet" @click="query.next()">重试</button></p>
        <button v-else-if="query.more" type="button" class="secondary" @click="query.next()">继续读取</button>
      </div>
    </template>
  </section>
</template>

<style scoped>
.efficiency{padding:22px;margin-bottom:22px}.efficiency-heading{display:flex;justify-content:space-between;align-items:start;gap:16px;flex-wrap:wrap}.efficiency h3{margin:0 0 6px}.efficiency h4{margin:24px 0 8px}.efficiency h5{margin:0 0 10px;font-size:13px}.efficiency-heading p,.efficiency-help{margin:0 0 10px;color:var(--muted);font-size:12px;line-height:1.8}.efficiency-warning{margin:0 0 10px;padding:10px 14px;border:1px solid #eadbb8;border-radius:8px;background:#fff9eb;color:#78622e;font-size:12px;line-height:1.8}.efficiency-error{color:#9b3c2f;font-size:12px;line-height:1.8;overflow-wrap:anywhere}.efficiency-tabs{display:flex;gap:6px;margin-top:20px}.efficiency-tabs button{border:1px solid var(--line);border-radius:6px;background:#fff;padding:6px 10px;font-size:12px;color:var(--muted)}.efficiency-tabs button.active{border-color:var(--teal);color:var(--teal)}.efficiency-scroll{position:relative;overflow-x:auto}.efficiency table{width:100%;min-width:640px;border-collapse:collapse;font-size:12px}.efficiency th,.efficiency td{padding:10px 8px;border-bottom:1px solid var(--line);text-align:left;font-weight:400;vertical-align:top}.efficiency thead th{color:var(--muted);white-space:nowrap}.efficiency small{display:block;color:var(--muted);line-height:1.7;overflow-wrap:anywhere}.efficiency-waiting{margin-top:14px;padding:16px;border:1px solid var(--line);border-radius:8px}.efficiency-waiting ul{list-style:none;margin:0 0 10px;padding:0}.efficiency-waiting li{display:flex;align-items:center;gap:14px;padding:10px 0;border-bottom:1px solid var(--line);font-size:12px}.efficiency-waiting li>div{flex:1;min-width:0;overflow-wrap:anywhere}.efficiency-hidden{position:absolute;width:1px;height:1px;overflow:hidden;clip-path:inset(50%)}
@media(max-width:650px){.efficiency{padding:17px 15px}.efficiency-tabs{margin:0 0 8px}.efficiency-waiting li{flex-wrap:wrap}.efficiency-waiting li>div{flex-basis:100%}.efficiency-waiting li>button{margin-left:auto}}
</style>
