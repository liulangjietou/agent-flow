<script setup lang="ts">
import { computed, onUnmounted, reactive, ref, watch } from 'vue'
import { api } from '../api'
import { usageKinds } from '../expenseHandling'
import { defaultFinancialFilter } from '../expenseFinancialReporting'
import { AgentInsightsQuery, countText, evaluationStatuses, failureText, millisText, percentText, priceStatuses, readAgentEvaluation, unpricedReasons, type AgentEvaluation } from '../agentInsights'

const MAX_REPORT_BYTES = 10 * 1024 * 1024
const props = defineProps<{ scopeKey: string; refreshVersion: number }>()
const query = reactive(new AgentInsightsQuery(api.agentInsights))
const dates = defaultFinancialFilter()
const filters = reactive({ from: dates.from, to: dates.to, kind: '', model: '' })
const models = ref<{ providerId: string; modelVersion: string }[]>([]), evaluation = ref<AgentEvaluation | null>(null), evaluationError = ref('')
const total = computed(() => query.report?.total)
const unpriced = computed(() => Object.entries(query.report?.unpriced ?? {}))
const modelName = (row: { providerId: string | null; modelVersion: string | null }) => row.providerId && row.modelVersion ? `${row.providerId} / ${row.modelVersion}` : '服务商没有返回模型'
async function refresh() {
  const model = filters.model === '' ? undefined : models.value[Number(filters.model)]
  await query.load(props.scopeKey, { from: filters.from, to: filters.to, ...(filters.kind ? { kind: filters.kind } : {}), ...(model ?? {}) })
  // 模型列表不受模型筛选影响，保留当前选择。
  if (query.report) { models.value = query.report.models; filters.model = model ? String(models.value.findIndex(row => row.providerId === model.providerId && row.modelVersion === model.modelVersion)) : '' }
}
let reading = 0
async function openEvaluation(event: Event) {
  const input = event.target as HTMLInputElement, file = input.files?.[0], current = ++reading
  evaluation.value = null; evaluationError.value = ''
  if (!file) return
  try {
    if (file.size > MAX_REPORT_BYTES) throw new Error('评测报告超过 10 MB，请检查文件。')
    const value = readAgentEvaluation(await file.text())
    if (current === reading) evaluation.value = value
  } catch (cause) { if (current === reading) evaluationError.value = (cause as Error).message }
  finally { input.value = '' }
}
function reset() { query.clear(); models.value = []; filters.model = ''; reading++; evaluation.value = null; evaluationError.value = '' }
watch(() => [filters.from, filters.to, filters.kind], () => { query.clear(); filters.model = ''; models.value = [] }, { flush: 'sync' })
watch(() => props.scopeKey, reset, { flush: 'sync' })
watch(() => props.refreshVersion, () => { if (query.report || query.error) void refresh() }, { flush: 'sync' })
onUnmounted(reset)
</script>

<template>
  <section class="panel insights" aria-labelledby="insights-title" :aria-busy="query.loading">
    <h3 id="insights-title">助手运行与效果</h3>
    <p class="insights-help">统计本租户全部助手运行，不显示人员、单据、提示词和材料内容。日期按开始执行的 UTC 自然日计算。</p>
    <form class="insights-filters" aria-label="助手统计范围" @submit.prevent="refresh">
      <label>开始日期（UTC）<input v-model="filters.from" type="date" required /></label>
      <label>结束日期（UTC）<input v-model="filters.to" type="date" required /></label>
      <label>用途<select v-model="filters.kind"><option value="">全部用途</option><option v-for="(name, kind) in usageKinds" :key="kind" :value="kind">{{ name }}</option></select></label>
      <label>模型<select v-model="filters.model" :disabled="!models.length"><option value="">{{ models.length ? '全部模型' : '统计后可选' }}</option><option v-for="(row, index) in models" :key="index" :value="String(index)">{{ modelName(row) }}</option></select></label>
      <button class="primary" :disabled="query.loading">{{ query.loading ? '统计中…' : '统计' }}</button>
    </form>
    <p v-if="query.error" class="insights-error" role="alert">{{ query.error }}</p>
    <template v-if="query.report && total">
      <p v-if="!total.runs" class="insights-help" role="status">这段时间没有符合条件的运行。</p>
      <template v-else>
        <dl class="insights-cards">
          <div><dt>运行</dt><dd>{{ countText(total.runs) }}</dd><small>未完成 {{ countText(total.unfinished) }}</small></div>
          <div><dt>成功率</dt><dd>{{ percentText(total.successRatePercent) }}</dd><small>成功 {{ countText(total.succeeded) }}，失败 {{ countText(total.failed) }}</small></div>
          <div><dt>执行耗时 P95</dt><dd>{{ millisText(total.executionP95Millis) }}</dd><small>{{ countText(total.executionSamples) }} 个样本</small></div>
          <div><dt>排队耗时 P95</dt><dd>{{ millisText(total.queueP95Millis) }}</dd><small>{{ countText(total.queueSamples) }} 个样本</small></div>
          <div><dt>已报告 Token</dt><dd>{{ countText(total.totalTokens) }}</dd><small>输入 {{ countText(total.inputTokens) }}，输出 {{ countText(total.outputTokens) }}；推理 {{ countText(total.reasoningTokens) }}（{{ countText(total.reasoningKnownRuns) }} 次有明细）</small></div>
          <div><dt>没有用量</dt><dd>{{ countText(total.notReportedRuns + total.invalidUsageRuns) }}</dd><small>未返回 {{ countText(total.notReportedRuns) }}，未通过校验 {{ countText(total.invalidUsageRuns) }}</small></div>
        </dl>
        <p v-if="total.unfinished" class="insights-help">未完成的运行可能仍在执行，也可能中断后没有记录结果，不计入成功率和耗时。</p>
        <p v-if="Object.keys(total.failures).length" class="insights-help">失败原因：{{ Object.entries(total.failures).map(([outcome, runs]) => `${failureText(outcome)} ${runs} 次`).join('，') }}</p>
        <p v-if="query.report.modelVersion && query.report.unattributedRuns" class="insights-help">另有 {{ query.report.unattributedRuns }} 次运行没有返回模型，无法归入所选模型。</p>

        <h4>按用途和模型</h4>
        <div class="insights-table"><table><thead><tr><th scope="col">用途</th><th scope="col">模型</th><th scope="col">运行</th><th scope="col">成功率</th><th scope="col">执行 P95</th><th scope="col">排队 P95</th><th scope="col">Token</th></tr></thead>
          <tbody><tr v-for="(row, index) in query.report.groups" :key="index"><td>{{ usageKinds[row.kind] }}</td><td>{{ modelName(row) }}</td><td>{{ countText(row.statistics.runs) }}</td><td>{{ percentText(row.statistics.successRatePercent) }}</td><td>{{ millisText(row.statistics.executionP95Millis) }}</td><td>{{ millisText(row.statistics.queueP95Millis) }}</td><td>{{ countText(row.statistics.totalTokens) }}</td></tr></tbody></table></div>

        <h4>估算成本</h4>
        <p v-if="priceStatuses[query.report.priceStatus]" :class="query.report.priceStatus === 'INVALID' ? 'insights-error' : 'insights-help'" :role="query.report.priceStatus === 'INVALID' ? 'alert' : undefined">{{ priceStatuses[query.report.priceStatus] }}</p>
        <div v-if="query.report.costs.length" class="insights-table"><table><thead><tr><th scope="col">模型</th><th scope="col">价格版本</th><th scope="col">运行</th><th scope="col">估算金额</th></tr></thead>
          <tbody><tr v-for="(row, index) in query.report.costs" :key="index"><td>{{ modelName(row) }}</td><td>{{ row.priceVersion }}</td><td>{{ countText(row.runs) }}</td><td>{{ row.currency }} {{ row.amount }}</td></tr></tbody></table></div>
        <p v-if="query.report.priceStatus === 'AVAILABLE' && unpriced.length" class="insights-help">没有估算的运行：{{ unpriced.map(([reason, runs]) => `${unpricedReasons[reason] ?? reason} ${runs} 次`).join('，') }}</p>
        <p v-if="query.report.costs.length" class="insights-help">按服务商返回的用量和价格文件估算，不是账单；不同币种分开合计。</p>

        <h4>人工复核</h4>
        <p v-if="!query.report.reviews.length" class="insights-help">这段时间没有可复核的运行。</p>
        <div v-else class="insights-table"><table><thead><tr><th scope="col">用途</th><th scope="col">采纳率</th><th scope="col">采纳前修改</th><th scope="col">字段未改比例</th><th scope="col">待复核</th></tr></thead>
          <tbody><tr v-for="row in query.report.reviews" :key="row.kind"><td>{{ usageKinds[row.kind] }}</td><td>{{ percentText(row.adoptionRatePercent) }}<small>{{ row.adopted }} / {{ row.reviewed }}</small></td><td>{{ percentText(row.modificationRatePercent) }}<small>{{ row.modifiedRuns }} / {{ row.comparedRuns }}</small></td><td>{{ percentText(row.fieldAgreementPercent) }}<small>{{ row.unchangedFields }} / {{ row.confirmedFields }}</small></td><td>{{ countText(row.awaitingReview) }}</td></tr></tbody></table></div>
        <p class="insights-help">字段未改比例只看人工勾选采用的字段，不等于字段准确率。采纳也不等于审批通过。</p>
      </template>
      <p class="insights-help">统计于 {{ new Date(query.report.generatedAt).toLocaleString('zh-CN') }}</p>
    </template>

    <h4>字段准确率与风险漏报率</h4>
    <p class="insights-help">这两项需要财务标注的样本，系统运行记录里没有。可以打开离线评测报告查看，文件只在本机读取，不会上传。</p>
    <label class="insights-file">选择评测报告<input type="file" accept="application/json,.json" @change="openEvaluation" /></label>
    <p v-if="evaluationError" class="insights-error" role="alert">{{ evaluationError }}</p>
    <div v-if="evaluation" class="insights-evaluation" role="status">
      <p><strong>{{ evaluation.status }}</strong> {{ evaluationStatuses[evaluation.status] }}</p>
      <dl class="insights-cards">
        <div><dt>字段准确率</dt><dd>{{ percentText(evaluation.fieldAccuracy) }}</dd><small>{{ evaluation.labelledFields }} 个标注字段</small></div>
        <div><dt>风险漏报率</dt><dd>{{ percentText(evaluation.riskMissRate) }}</dd><small>{{ evaluation.labelledRisks }} 个标注风险</small></div>
        <div><dt>样本</dt><dd>{{ evaluation.cases }}</dd><small>其中企业真实样本 {{ evaluation.enterpriseCases }}</small></div>
      </dl>
    </div>
  </section>
</template>

<style scoped>
.insights{padding:22px;margin-top:22px}.insights h3{margin:0 0 6px}.insights h4{margin:22px 0 8px;font-size:14px}.insights-help{color:var(--muted);font-size:12px;line-height:1.8;margin:0 0 12px}.insights-error{color:#a8402f;font-size:12px;line-height:1.8}
.insights-filters{display:flex;flex-wrap:wrap;gap:12px;align-items:end;margin-bottom:16px}.insights-filters label{display:grid;gap:6px;font-size:12px;max-width:100%}.insights-filters select{max-width:260px}
.insights-cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(170px,1fr));gap:12px;margin:0 0 14px}.insights-cards div{border:1px solid var(--line);border-radius:8px;padding:13px 15px;min-width:0}.insights-cards dt{color:var(--muted);font-size:12px}.insights-cards dd{margin:5px 0;font-size:20px;font-weight:600;overflow-wrap:anywhere}.insights small{display:block;color:var(--muted);font-size:11px;line-height:1.7}
.insights-table{overflow-x:auto;margin-bottom:12px}.insights-table table{width:100%;border-collapse:collapse;font-size:12px}.insights-table th,.insights-table td{text-align:left;padding:9px 10px;border-bottom:1px solid var(--line);vertical-align:top}.insights-table th{color:var(--muted);font-weight:500;white-space:nowrap}
.insights-file{display:grid;gap:6px;font-size:12px}.insights-evaluation{margin-top:12px;font-size:12px;line-height:1.8}
@media(max-width:650px){.insights{padding:17px 15px}}
</style>
