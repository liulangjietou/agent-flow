<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import FormFields from './FormFields.vue'
import { api, type ApiError, type Task } from '../api'
import { validatePayload, type FieldErrors } from '../formSchema'
import { changedFields, readEditableFields, type TaskEditableFields, type TaskFieldsInput } from '../taskFields'

/** 填写流程授权给当前节点的字段；保存后仍需办理任务。@author owlzhangfq@gmail.com */
const props = defineProps<{ task: Task; scopeKey: string; locked: boolean; serverErrors: FieldErrors }>()
const emit = defineEmits<{ save: [input: TaskFieldsInput]; dirty: [value: boolean]; refresh: [] }>()
const editable = ref<TaskEditableFields | null>(null), values = ref<Record<string, unknown>>({}), localErrors = ref<FieldErrors>({})
const loading = ref(false), error = ref('')
const stale = computed(() => !!editable.value && editable.value.applicationVersion !== props.task.version)
const changes = computed(() => editable.value ? changedFields(editable.value.formSchema, editable.value.values, values.value) : {})
const dirty = computed(() => Object.keys(changes.value).length > 0)
const errors = computed(() => ({ ...props.serverErrors, ...localErrors.value }))
let generation = 0, controller: AbortController | null = null
async function load() {
  const current = ++generation
  controller?.abort(); controller = new AbortController()
  editable.value = null; values.value = {}; localErrors.value = {}; error.value = ''; loading.value = true
  try {
    const value = readEditableFields(await api.taskFields(props.task.taskId, controller.signal), props.task.taskId)
    if (current === generation) { editable.value = value; values.value = { ...value.values } }
  } catch (cause) { if (current === generation) error.value = (cause as ApiError)?.message ?? '可填写字段读取失败，请重试。' }
  finally { if (current === generation) loading.value = false }
}
function reset() { if (editable.value && !props.locked) { values.value = { ...editable.value.values }; localErrors.value = {} } }
function save() {
  if (props.locked || !editable.value || stale.value || !dirty.value) return
  localErrors.value = validatePayload(editable.value.formSchema, values.value, true)
  if (Object.keys(localErrors.value).length) return
  emit('save', { expectedVersion: props.task.version, values: changes.value })
}
watch(dirty, value => emit('dirty', value))
watch([() => props.scopeKey, () => props.task.taskId, () => props.task.version], () => void load(), { immediate: true, flush: 'sync' })
onUnmounted(() => { generation++; controller?.abort(); emit('dirty', false) })
</script>

<template>
  <section v-if="loading || error || editable?.formSchema.fields.length" class="task-fields" aria-label="本节点填写">
    <h4>本节点填写</h4>
    <p v-if="loading" role="status">正在读取可填写的字段…</p>
    <div v-else-if="error" role="alert" class="fields-error"><p>{{ error }}</p><button type="button" class="secondary" :disabled="locked" @click="load">重新读取</button></div>
    <div v-else-if="stale" role="alert" class="fields-error"><p>申请已被其他操作更新，请刷新任务后再填写。</p><button type="button" class="secondary" :disabled="locked" @click="emit('refresh')">刷新任务</button></div>
    <form v-else-if="editable" @submit.prevent="save">
      <p>流程允许你在本节点填写以下字段。保存后会影响后续流程条件，并保留修改记录；保存不等于审批，仍需在下方办理。</p>
      <FormFields v-model="values" :schema="editable.formSchema" :disabled="locked" :errors="errors" @update:model-value="localErrors = {}" />
      <div class="fields-actions"><button type="button" class="secondary" :disabled="locked || !dirty" @click="reset">放弃修改</button><button class="primary" :disabled="locked || !dirty">{{ locked ? '请稍候…' : '保存填写' }}</button></div>
    </form>
  </section>
</template>

<style scoped>
.task-fields{border:1px solid var(--line);border-radius:8px;padding:16px 18px;margin:18px 0;background:var(--soft)}.task-fields h4{margin:0 0 8px}.task-fields p{font-size:12px;line-height:1.8;color:var(--muted)}.fields-error p{color:var(--red)}.fields-actions{display:flex;justify-content:flex-end;flex-wrap:wrap;gap:10px;margin-top:14px}
</style>
