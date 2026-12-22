<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { api, type ApiError, type Task } from '../api'
import { readTaskRouting, type TaskRoutingCommand, type TaskRoutingOptions } from '../taskRouting'

/** 退回到已办理的节点，或同意后追加一名审批人。@author owlzhangfq@gmail.com */
const props = defineProps<{ task: Task; scopeKey: string; locked: boolean }>()
const emit = defineEmits<{ execute: [command: TaskRoutingCommand]; close: []; refresh: [] }>()
const options = ref<TaskRoutingOptions | null>(null), loading = ref(false), error = ref('')
const mode = ref<'return' | 'append'>('return'), node = ref(''), user = ref(''), comment = ref('')
const stale = computed(() => !!options.value && options.value.applicationVersion !== props.task.version)
const available = computed(() => !!options.value && (options.value.returnTargets.length > 0 || options.value.additionalApprovers.length > 0))
const ready = computed(() => !stale.value && (mode.value === 'return' ? !!node.value && !!comment.value.trim() : !!user.value))
let generation = 0, controller: AbortController | null = null
async function load() {
  const current = ++generation
  controller?.abort(); controller = new AbortController()
  options.value = null; node.value = ''; user.value = ''; comment.value = ''; error.value = ''; loading.value = true
  try {
    const value = readTaskRouting(await api.taskRouting(props.task.taskId, controller.signal), props.task.taskId)
    if (current !== generation) return
    options.value = value
    mode.value = value.returnTargets.length ? 'return' : 'append'
  } catch (cause) { if (current === generation) error.value = (cause as ApiError)?.message ?? '办理选项读取失败，请重试。' }
  finally { if (current === generation) loading.value = false }
}
function execute() {
  if (props.locked || !options.value || !ready.value) return
  const expectedVersion = props.task.version, text = comment.value.trim()
  if (mode.value === 'return') {
    const target = options.value.returnTargets.find(item => item.nodeId === node.value)
    if (target) emit('execute', { kind: 'return', label: target.nodeName, input: { targetNodeId: target.nodeId, comment: text, expectedVersion } })
  } else if (options.value.additionalApprovers.includes(user.value)) {
    emit('execute', { kind: 'append', label: user.value, input: { targetUser: user.value, comment: text || undefined, expectedVersion } })
  }
}
watch([() => props.scopeKey, () => props.task.taskId, () => props.task.version], () => void load(), { immediate: true, flush: 'sync' })
onUnmounted(() => { generation++; controller?.abort() })
</script>

<template>
  <form class="task-action-form" @submit.prevent="execute">
    <h4>退回节点或追加审批人</h4>
    <p v-if="loading" role="status" class="task-action-help">正在读取可用选项…</p>
    <div v-else-if="error" role="alert" class="recipient-error"><p>{{ error }}</p><button type="button" class="secondary" :disabled="locked" @click="load">重新读取</button></div>
    <div v-else-if="stale" role="alert" class="recipient-error"><p>申请已被其他操作更新，请刷新任务后再办理。</p><button type="button" class="secondary" :disabled="locked" @click="emit('refresh')">刷新任务</button></div>
    <p v-else-if="!available" class="task-action-help">当前任务没有可退回的节点，也没有可追加的审批人。需要申请人修改时，请使用“退回申请”。</p>
    <template v-else-if="options">
      <label>办理方式<select v-model="mode" :disabled="locked"><option value="return" :disabled="!options.returnTargets.length">退回到已办理的节点</option><option value="append" :disabled="!options.additionalApprovers.length">同意，并再请一人审批</option></select></label>
      <template v-if="mode === 'return'">
        <p class="task-action-help">本轮继续审批，申请内容不变。所选节点及其后的节点都要重新办理。</p>
        <label>退回到<select v-model="node" :disabled="locked" required><option value="" disabled>请选择节点</option><option v-for="item in options.returnTargets" :key="item.nodeId" :value="item.nodeId">{{ item.nodeName }}</option></select></label>
      </template>
      <template v-else>
        <p class="task-action-help">你的同意会立即记录。对方也同意后，流程才进入下一步；对方仍可退回或驳回。</p>
        <label>追加审批人<select v-model="user" :disabled="locked" required><option value="" disabled>请选择审批账号</option><option v-for="item in options.additionalApprovers" :key="item" :value="item">{{ item }}</option></select></label>
      </template>
      <label>{{ mode === 'return' ? '退回原因（必填）' : '审批意见（选填）' }}<textarea v-model="comment" rows="3" maxlength="2000" :disabled="locked" :required="mode === 'return'" /></label>
    </template>
    <div class="form-actions"><button type="button" class="secondary" :disabled="locked" @click="emit('close')">取消</button><button v-if="available && !stale" class="primary" :disabled="locked || !ready">{{ locked ? '提交中…' : mode === 'return' ? '确认退回' : '同意并追加' }}</button></div>
  </form>
</template>

<style scoped>
.task-action-help{font-size:12px;line-height:1.8;margin:8px 0 18px;color:var(--muted)}.recipient-error{color:var(--red);font-size:12px;line-height:1.8}.task-action-form select{width:100%;padding:10px 12px;border:1px solid var(--line);border-radius:7px;background:#fff;color:var(--ink);font:inherit}.form-actions{flex-wrap:wrap}
</style>
