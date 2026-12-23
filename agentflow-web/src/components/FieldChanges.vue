<script setup lang="ts">
import { onUnmounted, ref, watch } from 'vue'
import FormFields from './FormFields.vue'
import { api, type ApiError } from '../api'
import { readFieldChanges, type TaskFieldChange } from '../taskFields'

/** 审批人填写或修改过的字段；没有修改时不占位置。@author owlzhangfq@gmail.com */
const props = defineProps<{ applicationId: string; scopeKey: string; version: number }>()
const changes = ref<TaskFieldChange[]>([]), error = ref('')
let generation = 0, loadedFor = '', controller: AbortController | null = null
async function load() {
  const current = ++generation
  controller?.abort(); controller = new AbortController()
  // 同一申请因保存而重读时保留已展开的记录；换申请或换账号必须立即清除。
  const target = JSON.stringify([props.scopeKey, props.applicationId])
  if (loadedFor !== target) { changes.value = []; loadedFor = target }
  error.value = ''
  try {
    const value = readFieldChanges(await api.fieldChanges(props.applicationId, controller.signal))
    if (current === generation) changes.value = value
  } catch (cause) { if (current === generation) error.value = (cause as ApiError)?.message ?? '修改记录读取失败，请重试。' }
}
watch([() => props.scopeKey, () => props.applicationId, () => props.version], () => void load(), { immediate: true, flush: 'sync' })
onUnmounted(() => { generation++; controller?.abort() })
</script>

<template>
  <div v-if="error" role="alert" class="changes-error"><p>审批修改记录：{{ error }}</p><button type="button" class="secondary" @click="load">重新读取</button></div>
  <details v-if="changes.length" class="field-changes">
    <summary>审批中修改过 {{ changes.length }} 次内容</summary>
    <p>提交轮次保留申请人提交的原文，以下为审批人填写前后的内容。</p>
    <article v-for="change in changes" :key="change.id">
      <h5>{{ change.actor }} · {{ change.nodeName ?? '审批节点' }} · 第 {{ change.roundNo }} 轮 · <time :datetime="change.changedAt">{{ new Date(change.changedAt).toLocaleString('zh-CN') }}</time></h5>
      <div><section aria-label="修改前"><strong>修改前</strong><FormFields :schema="change.formSchema" :model-value="change.before" readonly /></section><section aria-label="修改后"><strong>修改后</strong><FormFields :schema="change.formSchema" :model-value="change.after" readonly /></section></div>
    </article>
  </details>
</template>

<style scoped>
.field-changes{border:1px solid var(--line);border-radius:8px;padding:12px 16px;margin:18px 0;font-size:12px}.field-changes summary{cursor:pointer}.field-changes p{color:var(--muted);line-height:1.8}article{border-top:1px solid var(--line);padding:12px 0}article h5{margin:0 0 10px;font-size:12px}article>div{display:grid;grid-template-columns:1fr 1fr;gap:16px}.changes-error{color:var(--red);font-size:12px;margin:12px 0}
@media(max-width:650px){article>div{grid-template-columns:1fr}}
</style>
