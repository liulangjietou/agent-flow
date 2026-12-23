<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { api, type ApiError } from '../api'
import { choiceLabel, choiceName, readChoices, type OrganizationChoice } from '../organizationChoices'

/** 从组织目录选择人员或部门；只读时显示当前名称。@author owlzhangfq@gmail.com */
const props = defineProps<{ kind: OrganizationChoice['kind']; modelValue: unknown; readonly?: boolean; disabled?: boolean; inputId?: string; required?: boolean; invalid?: boolean; describedBy?: string }>()
const emit = defineEmits<{ 'update:modelValue': [value: string] }>()
const noun = computed(() => props.kind === 'PERSON' ? '人员' : '部门')
const id = computed(() => typeof props.modelValue === 'string' ? props.modelValue : '')
const selected = ref<OrganizationChoice | null>(null), nameError = ref(false), missing = ref(false)
const search = ref(''), results = ref<OrganizationChoice[]>([]), searched = ref(false), loading = ref(false), error = ref('')
let generation = 0, controller: AbortController | null = null, timer: ReturnType<typeof setTimeout> | undefined
const display = computed(() => !id.value ? '未填写' : selected.value ? choiceLabel(selected.value) : missing.value ? `找不到此${noun.value}` : nameError.value ? '名称读取失败' : '正在读取…')
async function resolveName() {
  const wanted = id.value
  nameError.value = false; missing.value = false
  if (selected.value?.id === wanted && selected.value.kind === props.kind) return
  selected.value = null
  if (!/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(wanted)) { missing.value = !!wanted; return }
  try {
    const found = await choiceName(props.kind, wanted)
    if (id.value === wanted) { selected.value = found; missing.value = !found }
  } catch { if (id.value === wanted) nameError.value = true }
}
async function load() {
  if (props.disabled) return
  const current = ++generation
  controller?.abort(); controller = new AbortController()
  loading.value = true; error.value = ''
  try {
    const found = readChoices(await api.organizationChoices(props.kind, search.value.trim(), controller.signal), props.kind)
    if (current === generation) { results.value = found; searched.value = true }
  } catch (cause) { if (current === generation) { results.value = []; error.value = (cause as ApiError)?.message ?? '组织目录读取失败，请重试。' } }
  finally { if (current === generation) loading.value = false }
}
/** 停止输入后再查，避免每个字符都发送请求。 */
function type(event: Event) {
  search.value = (event.target as HTMLInputElement).value
  clearTimeout(timer); timer = setTimeout(() => void load(), 300)
}
function choose(choice: OrganizationChoice) {
  if (props.disabled) return
  selected.value = choice; results.value = []; searched.value = false; search.value = ''
  emit('update:modelValue', choice.id)
}
function clear() { if (!props.disabled) emit('update:modelValue', '') }
watch([id, () => props.kind], () => void resolveName(), { immediate: true })
onUnmounted(() => { generation++; clearTimeout(timer); controller?.abort() })
</script>

<template>
  <span v-if="readonly">{{ display }}</span>
  <div v-else class="organization-choice" :aria-describedby="describedBy">
    <p v-if="id" class="choice-current"><strong>{{ display }}</strong><button type="button" :disabled="disabled" @click="clear">清除</button></p>
    <div class="choice-search"><input :id="inputId" :value="search" :disabled="disabled" maxlength="100" autocomplete="off" :placeholder="`输入名称查找${noun}`" :aria-required="required" :aria-invalid="invalid" @input="type" @keydown.enter.prevent="load" /><button type="button" class="secondary" :disabled="disabled || loading" @click="load">{{ loading ? '查找中…' : '查找' }}</button></div>
    <p v-if="error" role="alert" class="choice-error">{{ error }}</p>
    <ul v-else-if="searched" :aria-label="`${noun}查找结果`"><li v-for="choice in results" :key="choice.id"><button type="button" :disabled="disabled" @click="choose(choice)">{{ choiceLabel(choice) }}</button></li><li v-if="!results.length" role="status">没有找到在用的{{ noun }}。</li><li v-else-if="results.length === 20" role="status">仅显示前 20 项，可输入更完整的名称。</li></ul>
  </div>
</template>

<style scoped>
.choice-current{display:flex;align-items:center;gap:10px;font-size:12px;margin:0 0 8px}.choice-current button{font-size:11px;color:var(--deep)}.choice-search{display:flex;gap:8px}.choice-search input{flex:1;min-width:0;border:1px solid var(--line);border-radius:8px;background:#fbfcfc;color:var(--ink);padding:10px 12px;font-family:inherit;font-size:12px}.choice-search input[aria-invalid="true"]{border-color:var(--red)}.choice-error{color:var(--red);font-size:11px}ul{list-style:none;padding:4px;margin:8px 0 0;border:1px solid var(--line);border-radius:8px;max-height:220px;overflow:auto;font-size:12px}li button{display:block;width:100%;text-align:left;padding:8px 10px}li button:hover:not(:disabled){background:var(--soft)}li[role=status]{padding:8px 10px;color:var(--muted);font-size:11px}
</style>
