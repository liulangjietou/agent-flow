<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import FormFields from './FormFields.vue'
import { api, type ApiError, type Task } from '../api'
import { validatePayload, type FieldErrors, type FormSchema } from '../formSchema'
import { changedFields, clearedFields, readEditableFields, shownValues, type TaskEditableFields, type TaskFieldsInput } from '../taskFields'

/** 连续输入合并为一次预览。 */
const PREVIEW_DELAY = 300
/** 填写流程授权给当前节点的字段；保存后仍需办理任务。@author owlzhangfq@gmail.com */
const props = defineProps<{ task: Task; scopeKey: string; locked: boolean; serverErrors: FieldErrors }>()
const emit = defineEmits<{ save: [input: TaskFieldsInput]; dirty: [value: boolean]; refresh: []; lost: [] }>()
const panel = ref<HTMLElement | null>(null)
const editable = ref<TaskEditableFields | null>(null), values = ref<Record<string, unknown>>({}), localErrors = ref<FieldErrors>({})
const loading = ref(false), error = ref('')
// 显示条件由服务端按拟修改的内容求值；结果返回前不能保存，否则可能漏填或带上不适用的字段。
const previewed = ref<FormSchema | null>(null), previewing = ref(false), previewError = ref('')
const schema = computed<FormSchema>(() => previewed.value ?? editable.value?.formSchema ?? { schemaVersion: 1, fields: [] })
const shown = computed(() => shownValues(schema.value, values.value))
const cleared = computed(() => editable.value ? clearedFields(editable.value, schema.value) : [])
const stale = computed(() => !!editable.value && editable.value.applicationVersion !== props.task.version)
const changes = computed(() => editable.value ? changedFields(schema.value, editable.value.values, values.value) : {})
const dirty = computed(() => Object.keys(changes.value).length > 0)
const errors = computed(() => ({ ...props.serverErrors, ...localErrors.value }))
let generation = 0, controller: AbortController | null = null
let previewGeneration = 0, previewController: AbortController | null = null, previewTimer: ReturnType<typeof setTimeout> | undefined
function cancelPreview() { previewGeneration++; clearTimeout(previewTimer); previewController?.abort(); previewing.value = false; previewError.value = '' }
/** 改动集合随适用字段变化后会再次预览，条件只引用前面的字段，因此总会稳定。 */
function schedulePreview() {
  cancelPreview()
  if (!editable.value?.conditional || stale.value) return
  if (!dirty.value) { previewed.value = null; return }
  previewing.value = true
  previewTimer = setTimeout(() => void preview(), PREVIEW_DELAY)
}
/** 任务已不归本人办理时立即清除本地内容，不能继续展示或留到下一次打开。 */
function accessLost(cause: unknown) {
  if (![403, 404].includes((cause as ApiError)?.status)) return false
  generation++; cancelPreview(); previewed.value = null; editable.value = null; values.value = {}; localErrors.value = {}
  emit('lost'); return true
}
async function preview() {
  if (!editable.value || !dirty.value) return
  cancelPreview(); previewing.value = true
  const current = previewGeneration, taskId = props.task.taskId, expectedVersion = editable.value.applicationVersion
  previewController = new AbortController()
  try {
    const value = readEditableFields(await api.previewTaskFields(taskId, { expectedVersion, values: changes.value }, previewController.signal), taskId)
    if (current !== previewGeneration) return
    previewed.value = value.formSchema
  } catch (cause) { if (current === previewGeneration && !accessLost(cause)) previewError.value = (cause as ApiError)?.message ?? '未能核对需要填写的字段，请重试。' }
  finally { if (current === previewGeneration) previewing.value = false }
}
/** 表单只回传当前适用的字段，其余本地内容保持不变。 */
function edit(next: Record<string, unknown>) {
  const keys = new Set(schema.value.fields.map(field => field.key))
  values.value = { ...Object.fromEntries(Object.entries(values.value).filter(([key]) => !keys.has(key))), ...next }
  localErrors.value = {}
}
async function load() {
  const current = ++generation
  controller?.abort(); controller = new AbortController(); cancelPreview(); previewed.value = null
  editable.value = null; values.value = {}; localErrors.value = {}; error.value = ''; loading.value = true
  try {
    const value = readEditableFields(await api.taskFields(props.task.taskId, controller.signal), props.task.taskId)
    if (current === generation) { editable.value = value; values.value = { ...value.values } }
  } catch (cause) { if (current === generation) error.value = (cause as ApiError)?.message ?? '可填写字段读取失败，请重试。' }
  finally { if (current === generation) loading.value = false }
}
function reset() { if (editable.value && !props.locked) { values.value = { ...editable.value.values }; localErrors.value = {} } }
const savable = computed(() => !props.locked && !!editable.value && !stale.value)
/** 核对并取得本次提交内容；尚不能提交时返回空值，字段错误显示在原位置。 */
function prepare(): TaskFieldsInput | null {
  if (!savable.value || !dirty.value || previewing.value || previewError.value) return null
  localErrors.value = validatePayload(schema.value, shown.value, true)
  return Object.keys(localErrors.value).length ? null : { expectedVersion: props.task.version, values: changes.value }
}
function save() { const input = prepare(); if (input) emit('save', input) }
function focus() { panel.value?.scrollIntoView({ block: 'center' }); panel.value?.focus({ preventScroll: true }) }
defineExpose({ prepare, savable, focus })
watch(dirty, value => emit('dirty', value))
watch(() => JSON.stringify(changes.value), schedulePreview, { flush: 'sync' })
watch([() => props.scopeKey, () => props.task.taskId, () => props.task.version], () => void load(), { immediate: true, flush: 'sync' })
onUnmounted(() => { generation++; controller?.abort(); cancelPreview(); emit('dirty', false) })
</script>

<template>
  <section v-if="loading || error || editable?.formSchema.fields.length" ref="panel" tabindex="-1" class="task-fields" aria-label="本节点填写">
    <h4>本节点填写</h4>
    <p v-if="loading" role="status">正在读取可填写的字段…</p>
    <div v-else-if="error" role="alert" class="fields-error"><p>{{ error }}</p><button type="button" class="secondary" :disabled="locked" @click="load">重新读取</button></div>
    <div v-else-if="stale" role="alert" class="fields-error"><p>申请已被其他操作更新，请刷新任务后再填写。</p><button type="button" class="secondary" :disabled="locked" @click="emit('refresh')">刷新任务</button></div>
    <form v-else-if="editable" @submit.prevent="save">
      <p>流程允许你在本节点填写以下字段。保存后会影响后续流程条件，并保留修改记录；保存不等于审批，仍需在下方办理。</p>
      <FormFields :model-value="shown" :schema="schema" :disabled="locked" :errors="errors" @update:model-value="edit" />
      <p v-if="cleared.length" role="status">按修改后的内容，以下字段不再适用，保存后会清除：{{ cleared.map(field => field.label).join('、') }}。</p>
      <p v-if="previewing" role="status">正在核对需要填写的字段…</p>
      <div v-else-if="previewError" role="alert" class="fields-error"><p>{{ previewError }} 核对完成前不能保存，已填内容仍保留。</p><button type="button" class="secondary" :disabled="locked" @click="preview">重新核对</button></div>
      <div class="fields-actions"><button type="button" class="secondary" :disabled="locked || !dirty" @click="reset">放弃修改</button><button class="primary" :disabled="locked || !dirty || previewing || !!previewError">{{ locked ? '请稍候…' : '保存填写' }}</button></div>
    </form>
  </section>
</template>

<style scoped>
.task-fields{border:1px solid var(--line);border-radius:8px;padding:16px 18px;margin:18px 0;background:var(--soft)}.task-fields h4{margin:0 0 8px}.task-fields p{font-size:12px;line-height:1.8;color:var(--muted)}.fields-error p{color:var(--red)}.fields-actions{display:flex;justify-content:flex-end;flex-wrap:wrap;gap:10px;margin-top:14px}
</style>
