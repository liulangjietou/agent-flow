<script setup lang="ts">
import { ref, watch } from 'vue'
import { api, type ApiError } from '../api'

/** 删除从未提交的草稿；提交过的申请只提供作废。@author owlzhangfq@gmail.com */
const props = defineProps<{ applicationId: string; businessNo: string; version: number; disabled: boolean }>()
const emit = defineEmits<{ busy: [value: boolean]; deleted: [] }>()
const confirming = ref(false), deleting = ref(false), error = ref('')
watch(() => [props.applicationId, props.version], () => { confirming.value = false; error.value = '' })
async function remove() {
  if (props.disabled || deleting.value) return
  deleting.value = true; error.value = ''; emit('busy', true)
  let done = false
  try { await api.deleteDraft(props.applicationId, { expectedVersion: props.version }); done = true }
  catch (cause) { error.value = (cause as ApiError).message || '草稿没有删除，请稍后重试。' }
  finally { deleting.value = false; emit('busy', false) }
  if (done) emit('deleted')
}
</script>

<template>
  <section class="withdrawal-panel" aria-label="删除草稿">
    <template v-if="!confirming">
      <p>这份草稿还没有提交过，可以直接删除，单号随后可以重新使用。</p>
      <button type="button" class="return" :disabled="disabled" @click="confirming = true; error = ''">删除草稿</button>
    </template>
    <form v-else @submit.prevent="remove">
      <h3>确认删除草稿 {{ businessNo }}</h3><p>填写内容和附件会一并删除，不能恢复。</p>
      <p v-if="error" class="record-alert" role="alert">{{ error }}</p>
      <div class="form-actions"><button type="button" class="secondary" :disabled="deleting" @click="confirming = false">暂不删除</button><button class="return" :disabled="deleting || disabled">{{ deleting ? '正在删除…' : '确认删除草稿' }}</button></div>
    </form>
  </section>
</template>
