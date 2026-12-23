<script setup lang="ts">
import { computed, onUnmounted, reactive, ref, watch } from 'vue'
import { api } from '../api'
import { DefinitionSelection } from '../definitionSelection'
import type { DefinitionCatalogItem } from '../definitionCatalog'
import { expenseError, expenseTypes, type ExpenseDetail } from '../expenses'
import { emptyExpense, expenseContent, expenseDefinition, expenseDrafts, newExpenseLine, type ExpenseDraftState, type FinanceCatalog, type PrecheckView } from '../expenseDraft'
import DefinitionPicker from './DefinitionPicker.vue'
import ExpenseLineEditor from './ExpenseLineEditor.vue'
import ExpenseFundingPicker from './ExpenseFundingPicker.vue'
import ExpenseSubmission from './ExpenseSubmission.vue'
import ExpenseInvoiceAssist from './ExpenseInvoiceAssist.vue'
import ExpenseHandlingPanel from './ExpenseHandlingPanel.vue'
import PrecheckExplanationPanel from './PrecheckExplanationPanel.vue'
import ExpenseDraftAssistPanel from './ExpenseDraftAssistPanel.vue'
import { fillExpenseFromAssist, expenseAssistError, type ExpenseAssistDetail } from '../expenseDraftAssist'
import type { AdvanceOffsetSuggestion } from '../advanceOffsetSuggestion'
import { explanationError, patchFields, patchId, type ExpenseCorrectionSelection, type ExpenseCorrectionInput } from '../precheckExplanation'

const props = defineProps<{ scopeKey: string; initial?: ExpenseDetail; locked?: boolean }>()
const emit = defineEmits<{ close: []; submitted: [applicationId: string]; busy: [value: boolean] }>()
const state = ref<ExpenseDraftState>({ detail: null, content: emptyExpense(), businessNo: '', definition: null, baseline: JSON.stringify(emptyExpense()), pending: null, requiresRefresh: false })
const catalog = ref<FinanceCatalog | null>(null), loading = ref(false), saving = ref(false), childBusy = ref(false), error = ref(''), notice = ref(''), discard = ref(false)
const assistBusy = ref(false), handlingBusy = ref(false)
const explanationBusy = ref(false), explanationDirty = ref(false), explanationRefresh = ref(0)
const draftAssistBusy = ref(false), draftAssistDirty = ref(false)
const handlingRefresh = ref(0)
const handlingDraft = ref<{ taskId: string; brief: string; runId?: string }>()
/** 已确认票据沿原草稿任务继续，种子正文仍须在模型预览中明确授权。 */
function continueHandlingDraft(value: { taskId: string; brief: string; runId?: string }) {
  handlingDraft.value = value; navigateHandling('draft')
}
const draftLocked = computed(() => draftAssistBusy.value || draftAssistDirty.value)
const explanationLocked = computed(() => explanationBusy.value || explanationDirty.value)
const assistantLocked = computed(() => explanationLocked.value || draftLocked.value || handlingBusy.value)
const selection = reactive(new DefinitionSelection(api.searchDefinitions, api.getDefinition))
const sessionKey = computed(() => props.initial?.id ?? '')
const dirty = computed(() => !!state.value.correction || JSON.stringify(state.value.content) !== state.value.baseline || !state.value.detail && !!state.value.businessNo.trim())
const blocked = computed(() => props.locked || saving.value || childBusy.value || assistBusy.value || assistantLocked.value || state.value.requiresRefresh)
const entity = computed(() => catalog.value?.legalEntities.find(value => value.id === state.value.content.legalEntityId))
const lineEditors = ref<Array<{ lineNo: number; focusFinding: (code: string) => void }>>([])
/** 按稳定行号定位当前已保存草稿，删除行、脏内容及写入锁定都不能借用旧预检。 */
function locateFinding(finding: PrecheckView['findings'][number]) {
  if (blocked.value || dirty.value) return
  lineEditors.value.find(editor => editor.lineNo === finding.lineNo)?.focusFinding(finding.code)
}
const editorRoot = ref<HTMLElement | null>(null)
/** 同一编辑器内定位已有用例，不自动执行写入或跳过来源确认。 */
function navigateHandling(target: 'invoice' | 'draft' | 'check' | 'explanation') {
  editorRoot.value?.querySelector<HTMLElement>(`[data-handling="${target}"]`)?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}
let epoch = 0, controller: AbortController | null = null, leaving = false
function preserve() { expenseDrafts.put(props.scopeKey, sessionKey.value, state.value) }
function stop() { epoch++; controller?.abort(); controller = null; selection.clear() }
function initialize() {
  leaving = false
  handlingDraft.value = undefined
  draftAssistBusy.value = false; draftAssistDirty.value = false; handlingBusy.value = false
  explanationBusy.value = false; explanationDirty.value = false; explanationRefresh.value = 0
  stop(); loading.value = false; saving.value = false; childBusy.value = false; assistBusy.value = false; discard.value = false; error.value = ''; notice.value = ''; catalog.value = null
  const restored = expenseDrafts.get(props.scopeKey, sessionKey.value)
  const detail = props.initial ? JSON.parse(JSON.stringify(props.initial)) as ExpenseDetail : null
  state.value = restored ?? { detail, content: detail?.content ?? emptyExpense(), businessNo: detail?.businessNo ?? '', definition: null,
    baseline: JSON.stringify(detail?.content ?? emptyExpense()), pending: null, requiresRefresh: false }
  if (restored) notice.value = '已恢复本页暂存的填报内容，请核对后继续。'
  if (props.scopeKey) void loadCatalog()
}
async function loadCatalog() {
  if (loading.value || saving.value || childBusy.value || assistBusy.value || assistantLocked.value) return
  controller?.abort(); const version = ++epoch, request = new AbortController(); controller = request
  loading.value = true; catalog.value = null; error.value = ''
  const timeout = setTimeout(() => { if (version === epoch) { epoch++; request.abort(); loading.value = false; error.value = '财务目录读取超时，请重试。' } }, 12_000)
  try {
    const value = await api.financeCatalog(request.signal)
    if (version !== epoch) return
    if (!(Date.parse(value.validUntil) > Date.now())) throw new Error('Expired catalog')
    catalog.value = value
  } catch { if (version === epoch) error.value = '当前无法读取本人财务目录，请检查财务连接后重试。' }
  finally { clearTimeout(timeout); if (version === epoch) { loading.value = false; controller = null } }
}
async function selectDefinition(item: DefinitionCatalogItem) {
  if (blocked.value || state.value.detail) return
  state.value.definition = null; error.value = ''
  const version = epoch
  const definition = await selection.load(props.scopeKey, item.id, { startEnabledOnly: true })
  if (version !== epoch || !definition) return
  if (!expenseDefinition(definition)) { error.value = '所选版本不支持结构化费用，请选择包含费用明细和财务审批职责的费用流程。'; return }
  state.value.definition = definition
}
function addLine() {
  if (blocked.value || !entity.value) return
  state.value.content.lines.push(newExpenseLine(state.value.content, entity.value.baseCurrency))
}
async function save() {
  if (blocked.value || loading.value || selection.loading || !catalog.value) return
  error.value = ''; notice.value = ''; discard.value = false
  const detail = state.value.detail, definition = state.value.definition
  if (!detail && (!definition || !expenseDefinition(definition) || !state.value.businessNo.trim())) { error.value = '请填写费用单编号并选择可发起的费用流程。'; return }
  let content
  try { content = expenseContent(state.value.content, catalog.value) }
  catch (cause) { error.value = (cause as Error).message; return }
  const correction = state.value.correction
  if (correction && (!detail || correction.applicationVersion !== detail.applicationVersion || correction.financialVersion !== detail.financialVersion
      || Date.parse(correction.validUntil) <= Date.now())) { error.value = '补正依据已过期或版本已变化。请退出补正，保存当前修改后重新预检。'; return }
  const structured = !!correction?.selectedPatchIds?.length
  if (structured && JSON.stringify(state.value.content) !== state.value.baseline) { error.value = '逐项应用差异前请保留原费用内容；已有手工编辑时，请取消差异勾选后按当前表单保存。'; return }
  const body = structured ? { expectedRunVersion: correction!.expectedRunVersion, applicationVersion: correction!.applicationVersion,
    financialVersion: correction!.financialVersion, selectedPatchIds: [...correction!.selectedPatchIds!], comment: correction!.comment } : correction ? { expectedRunVersion: correction.expectedRunVersion, applicationVersion: correction.applicationVersion,
    financialVersion: correction.financialVersion, selectedIssueIds: correction.selectedIssueIds, comment: correction.comment, content }
    : detail ? { applicationVersion: detail.applicationVersion, financialVersion: detail.financialVersion, content }
    : { businessNo: state.value.businessNo.trim(), processKey: definition!.key, definitionVersion: definition!.version, content }
  const path = correction ? `/expense-reports/${encodeURIComponent(detail!.id)}/precheck-explanations/${encodeURIComponent(correction.runId)}/correct${structured ? '/structured' : ''}`
    : detail ? `/expense-reports/${encodeURIComponent(detail.id)}/revise` : '/expense-reports'
  const version = epoch, scope = props.scopeKey
  state.value.pending = { path, body: JSON.stringify(body) }; preserve(); saving.value = true
  try {
    if (correction) {
      const receipt = structured ? await api.correctExpenseFields(detail!.id, correction.runId, body as Parameters<typeof api.correctExpenseFields>[2])
        : await api.correctExpense(detail!.id, correction.runId, body as ExpenseCorrectionInput)
      if (version !== epoch) return
      if (!expenseDrafts.acknowledge(scope, path, JSON.stringify(body), receipt.expense, receipt.precheckId)) throw new Error('Expense correction receipt mismatch')
      notice.value = '补正已保存，正在核对新预检结果。检查通过后仍需本人确认提交审批。'
      explanationRefresh.value++
      return
    }
    const result = detail ? await api.reviseExpense(detail.id, body as Parameters<typeof api.reviseExpense>[1]) : await api.createExpense(body as Parameters<typeof api.createExpense>[0])
    if (version !== epoch) return
    if (!expenseDrafts.acknowledge(scope, path, JSON.stringify(body), result)) throw new Error('Expense save receipt mismatch')
    notice.value = '费用内容已保存。选择本次任职与会计日期后，可继续预检。'
  } catch (cause) {
    if (version !== epoch) return
    error.value = correction ? explanationError(cause) : expenseError(cause); state.value.requiresRefresh = true
    const status = (cause as { status?: number }).status
    if (status && status >= 400 && status < 500 && status !== 401) state.value.pending = null
  } finally { if (version === epoch) { saving.value = false; preserve() } }
}
/** 解释已由子面板核对；编辑器再次绑定当前单据版本，随后只由员工修改费用字段。 */
function beginCorrection(selection: ExpenseCorrectionSelection) {
  const detail = state.value.detail
  if (blocked.value || dirty.value || !detail?.editable || selection.applicationVersion !== detail.applicationVersion
      || selection.financialVersion !== detail.financialVersion || Date.parse(selection.validUntil) <= Date.now()) return
  state.value.correction = { ...selection, selectedPatchIds: [] }; error.value = ''; notice.value = '请按下方清单核对并编辑费用，完成后确认补正并重新预检。'
}
/** 退出补正保留人工编辑内容；结果未知的请求必须先恢复，不能换新键保存。 */
function cancelCorrection() {
  if (saving.value || props.locked || state.value.pending) return
  state.value.correction = null
  notice.value = '已退出补正，当前人工编辑内容保留，尚未记录采纳。'
}
function close() {
  if (saving.value || childBusy.value || assistBusy.value || assistantLocked.value || props.locked) return
  if (dirty.value || state.value.pending) { discard.value = true; return }
  leave()
}
function leave() { if (!saving.value && !childBusy.value && !assistBusy.value && !assistantLocked.value && !props.locked) { leaving = true; expenseDrafts.clear(props.scopeKey, sessionKey.value); emit('close') } }
function submitted(applicationId: string) { leaving = true; expenseDrafts.clear(props.scopeKey, sessionKey.value); emit('submitted', applicationId) }
/** 只改写当前未变动草稿；脏状态立即关闭提交入口，保存后必须重新预检。 */
function applyOffsets(suggestion: AdvanceOffsetSuggestion) {
  const detail = state.value.detail
  if (blocked.value || dirty.value || !detail?.editable || !props.scopeKey || suggestion.reportId !== detail.id
    || suggestion.applicationId !== detail.applicationId || suggestion.applicationVersion !== detail.applicationVersion
    || suggestion.financialVersion !== detail.financialVersion || !(Date.parse(suggestion.validUntil) > Date.now())) return
  state.value.content.advanceOffsets = suggestion.items.map(row => ({ advanceId: row.advanceId, amount: { ...row.amount } }))
  notice.value = '已将借款建议填入草稿。可继续调整；保存后请重新预检。'
}
/** 确认记录只追加到干净的本地草稿；金额和补贴继续由原编辑与保存链路处理。 */
function applyDraftAssist(run: ExpenseAssistDetail) {
  if (blocked.value || dirty.value || !state.value.detail || !catalog.value) return
  try {
    state.value.content = fillExpenseFromAssist(state.value.content, state.value.detail, catalog.value, run)
    error.value = ''; notice.value = '已追加确认的费用行，尚未保存。请填写金额和分摊金额，核对补贴后保存并重新预检。'
  } catch (cause) { error.value = expenseAssistError(cause) }
}
/** 冲突后明确放弃本地内容并读取服务器版本，不自动用新版本再次写入。 */
async function reloadSaved() {
  if (saving.value || childBusy.value || assistBusy.value || assistantLocked.value || props.locked || state.value.pending || !state.value.detail) return
  const version = epoch, id = state.value.detail.id, applicationId = state.value.detail.applicationId, request = new AbortController()
  controller = request; saving.value = true; error.value = ''
  const timeout = setTimeout(() => { if (version === epoch) { epoch++; request.abort(); saving.value = false; error.value = '服务器版本读取超时，请重试。' } }, 12_000)
  try {
    const detail = await api.expenseReport(id, undefined, request.signal)
    if (version !== epoch) return
    if (detail.id !== id || detail.applicationId !== applicationId || !detail.editable) { error.value = '当前单据不能继续编辑，请返回费用详情核对。'; return }
    state.value = { ...state.value, detail, content: detail.content, baseline: JSON.stringify(detail.content), pending: null, requiresRefresh: false, correction: null, queuedPrecheckId: undefined }
    discard.value = false; notice.value = '已载入服务器内容；请重新核对后保存。'
  } catch (cause) { if (version === epoch) error.value = expenseError(cause) }
  finally { clearTimeout(timeout); if (version === epoch) { saving.value = false; controller = null } }
}
const unsubscribe = expenseDrafts.subscribe((scope, key) => {
  if (scope !== props.scopeKey || key !== sessionKey.value) return
  const restored = expenseDrafts.get(scope, key)
  if (restored) { state.value = restored; error.value = ''; notice.value = '原保存结果已确认，请核对内容后继续。' }
})
watch(() => [props.scopeKey, props.initial?.id], initialize, { immediate: true, flush: 'sync' })
watch(state, preserve, { deep: true, flush: 'sync' })
watch(() => childBusy.value || draftAssistBusy.value || explanationBusy.value, (busy, previous) => { if (previous && !busy) handlingRefresh.value++ })
watch(() => [saving.value, childBusy.value, assistBusy.value, assistantLocked.value, dirty.value, !!state.value.pending], () => emit('busy', saving.value || childBusy.value || assistBusy.value || assistantLocked.value || dirty.value || !!state.value.pending), { immediate: true, flush: 'sync' })
onUnmounted(() => { if (!leaving) preserve(); stop(); unsubscribe(); emit('busy', false) })
</script>

<template>
  <section ref="editorRoot" class="expense-editor" aria-label="报销填报">
    <div class="editor-heading"><div><p class="eyebrow">EXPENSE APPLICATION</p><h3>{{ state.detail ? '编辑报销与提交' : '填写新的报销单' }}</h3><p>{{ state.detail ? `${state.businessNo} · 保存后沿用原流程版本` : '先填写费用并保存，再核对本轮财务事实。' }}</p></div><button type="button" class="secondary" :disabled="saving || childBusy || assistBusy || assistantLocked || locked" @click="close">返回</button></div>
    <p v-if="notice" class="editor-notice" role="status">{{ notice }}</p>
    <p v-if="error || selection.error" class="editor-error" role="alert">{{ error || selection.error }}</p>
    <div v-if="discard" class="discard-confirmation" role="group" aria-label="处理未保存的费用内容"><p>本地内容尚未保存。返回会放弃这些修改；已经保存的单据和待恢复请求仍保留。</p><button type="button" class="secondary" @click="discard = false">继续填写</button><button type="button" class="return" :disabled="saving || childBusy || assistBusy || assistantLocked || locked" @click="leave">放弃本地修改并返回</button></div>
    <div v-if="state.requiresRefresh && !state.pending" class="editor-notice"><p>请先核对服务器当前版本。读取会替换本地未保存内容，不会自动再次保存。</p><button v-if="state.detail" type="button" class="secondary" :disabled="saving || childBusy || assistBusy || assistantLocked || locked" @click="reloadSaved">放弃本地修改并读取服务器版本</button><button v-else type="button" class="secondary" :disabled="locked" @click="state.requiresRefresh = false">修正填报内容</button></div>
    <ExpenseHandlingPanel v-if="state.detail" :report="state.detail" :scope-key="scopeKey" :dirty="dirty" :refresh-version="handlingRefresh + explanationRefresh" :locked="!!locked || saving || childBusy || assistBusy || explanationLocked || draftLocked || state.requiresRefresh" @busy="handlingBusy = $event" @navigate="navigateHandling" @draft="continueHandlingDraft" />
    <p v-if="loading" class="editor-help" role="status">正在读取本人可用的财务目录…</p>
    <button type="button" class="quiet catalog-refresh" :disabled="loading || saving || childBusy || assistBusy || assistantLocked || locked" @click="loadCatalog">{{ catalog ? '刷新财务目录' : '重试财务目录' }}</button>
    <section v-if="state.correction" class="correction-checklist" aria-label="本次补正清单">
      <h4>核对建议并修改费用</h4>
      <p>依据有效至 {{ new Date(state.correction.validUntil).toLocaleString('zh-CN') }}。确认时将保存当前费用，并沿用原任职和会计日期重新预检。</p>
      <article v-for="item in state.correction.items" :key="item.issueSourceId"><p>{{ item.explanation }}</p><ol><li v-for="step in item.corrections" :key="step">{{ step }}</li></ol>
        <div v-for="patch in item.patches ?? []" :key="patchId(patch)" class="field-diff">
          <label><input v-model="state.correction.selectedPatchIds" type="checkbox" :value="patchId(patch)" :disabled="blocked || JSON.stringify(state.content) !== state.baseline && !state.correction.selectedPatchIds?.includes(patchId(patch))" />采纳第 {{ patch.lineNo }} 行 · {{ patchFields[patch.field] }}</label>
          <dl><dt>修改前</dt><dd>{{ patch.beforeValue || '（空）' }}</dd><dt>修改后</dt><dd>{{ patch.afterValue || '（空）' }}</dd><dt>影响</dt><dd>{{ patch.impact }}</dd></dl>
          <details><summary>原问题和依据</summary><p>{{ item.explanation }}</p><p v-for="reference in item.evidence" :key="reference.sourceId">{{ state.correction.sources?.find(source => source.reference.sourceId === reference.sourceId)?.label ?? reference.sourceId }}：{{ state.correction.sources?.find(source => source.reference.sourceId === reference.sourceId)?.content }}<small>来源摘要 {{ reference.contentDigest }}</small></p></details>
        </div>
      </article>
      <p v-if="state.correction.selectedPatchIds?.length">只应用已勾选的 {{ state.correction.selectedPatchIds.length }} 处差异；服务器将核对修改前值，并执行原费用校验及重新预检。</p>
      <button type="button" class="quiet" :disabled="saving || locked || !!state.pending" @click="cancelCorrection">退出补正，保留当前编辑</button>
    </section>
    <form v-if="catalog" novalidate @submit.prevent="save">
      <fieldset :disabled="blocked || loading || selection.loading">
        <div v-if="!state.detail" class="definition-choice"><label>费用单编号<input v-model="state.businessNo" maxlength="128" required placeholder="填写业务编号" /></label><DefinitionPicker label="费用流程" :scope-key="scopeKey" :selected-id="state.definition?.id" :selected-label="state.definition ? `${state.definition.name} · v${state.definition.version}` : undefined" start-enabled-only startable published-only :locked="blocked || selection.loading" @select="selectDefinition" /><p v-if="selection.loading" class="editor-help">正在核对所选版本…</p></div>
        <div class="editor-basics"><label class="title-field">报销标题<input v-model="state.content.title" maxlength="256" required /></label><label>费用法人<select v-model="state.content.legalEntityId" :disabled="!!state.content.lines.length || !!state.content.advanceOffsets.length" required><option value="" disabled>请选择法人</option><option v-if="state.content.legalEntityId && !entity" :value="state.content.legalEntityId">原法人当前不可用</option><option v-for="legalEntity in catalog.legalEntities" :key="legalEntity.id" :value="legalEntity.id">{{ legalEntity.name }} · {{ legalEntity.baseCurrency }}</option></select></label><label>费用类型<select v-model="state.content.type"><option v-for="(label, value) in expenseTypes" :key="value" :value="value">{{ label }}</option></select></label></div>
        <p v-if="state.content.lines.length || state.content.advanceOffsets.length" class="editor-help">修改法人前，请先移除费用行和借款引用，避免混入另一法人的成本归属。</p>
        <p v-if="entity" class="editor-help">{{ entity.paperReceiptRequired ? '该法人要求提交纸质原件，后续需在收单节点签收。' : '该法人当前不要求纸质原件签收。' }}</p>
        <ExpenseLineEditor v-for="(line, index) in state.content.lines" ref="lineEditors" :key="line.lineNo" v-model="state.content.lines[index]!" :catalog="catalog" :legal-entity-id="state.content.legalEntityId" :report-type="state.content.type" :scope-key="scopeKey" :locked="!!blocked" @remove="state.content.lines.splice(index, 1)" />
        <button type="button" class="secondary" :disabled="blocked || !entity || state.content.lines.length >= 200" @click="addLine">＋ 添加费用行</button>
        <ExpenseInvoiceAssist data-handling="invoice" v-model="state.content" :scope-key="scopeKey" :report-id="state.detail?.id" :locked="!!locked || saving || childBusy || loading || assistantLocked || state.requiresRefresh" @busy="assistBusy = $event" />
        <ExpenseFundingPicker v-model="state.content" :scope-key="scopeKey" :report-id="state.detail?.id" :base-currency="entity?.baseCurrency ?? ''" :locked="!!blocked" />
        <div class="save-toolbar"><span>{{ dirty ? '有未保存的内容' : state.detail ? '当前费用内容已保存' : '允许先保存不含费用行的草稿' }}</span><button class="primary" :disabled="blocked || loading || selection.loading || !state.detail && !state.definition">{{ saving ? '正在保存…' : state.correction?.selectedPatchIds?.length ? '应用所选差异并重新预检' : state.correction ? '确认补正并重新预检' : '保存费用草稿' }}</button></div>
      </fieldset>
    </form>
    <ExpenseDraftAssistPanel data-handling="draft" v-if="state.detail && catalog" :scope-key="scopeKey" :report="state.detail" :catalog="catalog" :handling-draft="handlingDraft" :application-dirty="dirty" :locked="!!locked || saving || childBusy || assistBusy || explanationLocked || handlingBusy || loading || state.requiresRefresh" @busy="draftAssistBusy = $event" @dirty="draftAssistDirty = $event" @fill="applyDraftAssist" />
    <p v-else-if="!state.detail" class="editor-help">保存费用草稿后，可按行程生成费用行、类别和分摊建议。</p>
    <ExpenseSubmission data-handling="check" v-if="state.detail?.editable && !dirty && !state.requiresRefresh && entity" :detail="state.detail" :queued-precheck-id="state.queuedPrecheckId" :scope-key="scopeKey" :time-zone="entity.timeZone" :locked="!!locked || saving || assistBusy || assistantLocked" @busy="childBusy = $event" @submitted="submitted" @offsets="applyOffsets" @checked="explanationRefresh++" @locate="locateFinding" />
    <p v-else-if="state.detail && dirty" class="editor-help">请先保存当前修改，再执行费用预检或提交。</p>
    <PrecheckExplanationPanel data-handling="explanation" v-if="state.detail" correction-enabled :report-id="state.detail.id" :scope-key="scopeKey" :application-version="state.detail.applicationVersion" :financial-version="state.detail.financialVersion" :editable="state.detail.editable" :application-dirty="dirty" :refresh-version="explanationRefresh" :locked="!!locked || saving || childBusy || assistBusy || draftLocked || handlingBusy || loading || state.requiresRefresh" @busy="explanationBusy = $event" @dirty="explanationDirty = $event" @correct="beginCorrection" />
  </section>
</template>

<style scoped>
.field-diff{padding:14px;margin:12px 0;background:white;border:1px solid var(--line);border-radius:8px}.expense-editor .field-diff label{display:flex;align-items:center}.expense-editor .field-diff input{width:auto;margin:0}.field-diff dl{display:grid;grid-template-columns:70px 1fr;gap:8px}.field-diff dd{margin:0;white-space:pre-wrap}.correction-checklist{margin:16px 0;padding:18px;background:#edf9f5;border:1px solid var(--line);border-radius:10px;font-size:13px;line-height:1.8;overflow-wrap:anywhere}.correction-checklist h4{margin:0}.expense-editor{background:white;border:1px solid var(--line);border-radius:16px;padding:28px;min-width:0}.editor-heading{display:flex;justify-content:space-between;gap:20px;align-items:start}.editor-heading h3{font-size:23px;margin:9px 0}.editor-heading p:not(.eyebrow){font-size:12px;color:var(--muted);line-height:1.8;overflow-wrap:anywhere}.editor-heading button{flex-shrink:0}.expense-editor fieldset{margin:0;padding:0;border:0;min-width:0}.definition-choice{padding:20px 0;border-bottom:1px solid var(--line);margin-bottom:20px}.expense-editor label{display:grid;gap:8px;font-size:12px;min-width:0;margin:14px 0}.expense-editor input,.expense-editor select{font:inherit;width:100%;min-width:0;padding:11px;border:1px solid var(--line);border-radius:7px;background:#fff;color:var(--ink)}.editor-basics{display:grid;grid-template-columns:1fr 1fr;gap:0 18px}.title-field{grid-column:1/-1}.editor-help{font-size:12px;color:var(--muted);line-height:1.8}.catalog-refresh{font-size:12px;color:var(--deep);margin:8px 0}.editor-error,.editor-notice{font-size:12px;padding:14px;border-radius:9px;line-height:1.8;overflow-wrap:anywhere}.editor-error{color:var(--red);background:#fff1ed}.editor-notice{background:#edf9f5;color:var(--deep)}.save-toolbar{display:flex;justify-content:space-between;align-items:center;gap:16px;padding-top:20px;border-top:1px solid var(--line)}.save-toolbar span{font-size:12px;color:var(--muted)}.discard-confirmation{border:1px solid #ecc3b7;background:#fff6f1;padding:16px;font-size:12px;line-height:1.8;border-radius:10px}.discard-confirmation button{margin:4px 10px 4px 0}@media(max-width:650px){.expense-editor{padding:16px}.editor-basics{grid-template-columns:1fr}.editor-heading h3{font-size:20px}.save-toolbar{flex-wrap:wrap}}
</style>
