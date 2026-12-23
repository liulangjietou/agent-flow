<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { api, type ApiError, type UrgeReceipt } from '../api'

/** 申请人催办当前处理人；不改变申请内容、任务或处理期限。@author owlzhangfq@gmail.com */
const props = defineProps<{ applicationId: string; version: number; disabled: boolean }>()
const emit = defineEmits<{ busy: [value: boolean] }>()
const opened = ref(false), sending = ref(false), comment = ref(''), error = ref('')
const receipt = ref<UrgeReceipt | null>(null)
const input = ref<HTMLTextAreaElement | null>(null)
const nextTime = computed(() => receipt.value ? new Date(receipt.value.nextAllowedAt).toLocaleString('zh-CN') : '')
watch(() => [props.applicationId, props.version], () => { opened.value = false; comment.value = ''; error.value = ''; receipt.value = null })
async function open() {
  if (props.disabled || sending.value) return
  opened.value = true; error.value = ''
  await nextTick(); input.value?.focus()
}
function dismiss() { opened.value = false; comment.value = ''; error.value = '' }
async function send() {
  if (props.disabled || sending.value) return
  sending.value = true; error.value = ''; emit('busy', true)
  try {
    receipt.value = await api.urgeApplication(props.applicationId, { comment: comment.value.trim() || undefined })
    opened.value = false; comment.value = ''
  } catch (cause) { error.value = (cause as ApiError).message || '催办没有发送，请稍后重试。' }
  finally { sending.value = false; emit('busy', false) }
}
</script>

<template>
  <section class="withdrawal-panel" aria-label="催办审批">
    <template v-if="!opened">
      <p>等待时间较长时，可以提醒当前处理人。</p>
      <p v-if="receipt" class="field-help" role="status">已提醒 {{ receipt.recipients }} 位处理人，{{ nextTime }} 之后可以再次催办。</p>
      <button type="button" class="secondary" :disabled="disabled" @click="open">催办</button>
    </template>
    <form v-else @submit.prevent="send">
      <h3>催办当前处理人</h3>
      <label>留言（选填）<textarea ref="input" v-model="comment" rows="2" maxlength="200" :disabled="sending || disabled" placeholder="例如：合同周五到期，烦请尽快处理" /></label>
      <p v-if="error" class="record-alert" role="alert">{{ error }}</p>
      <div class="form-actions"><button type="button" class="secondary" :disabled="sending" @click="dismiss">取消</button><button class="primary" :disabled="sending || disabled">{{ sending ? '正在发送…' : '发送提醒' }}</button></div>
    </form>
  </section>
</template>
