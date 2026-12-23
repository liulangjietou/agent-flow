<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { api, type ApiError } from '../api'
import { readReassignableTasks, readReassignmentTargets, reassignmentInput, type ReassignableTask } from '../taskReassignment'

const props = defineProps<{ applicationId: string; roundNo: number; version: number; scopeKey: string; locked: boolean }>()
const emit = defineEmits<{ changed: []; busy: [value: boolean] }>()
const tasks = ref<ReassignableTask[]>([]), targets = ref<string[]>([]), selected = ref<ReassignableTask | null>(null)
const target = ref(''), reason = ref(''), error = ref(''), loading = ref(false), choosing = ref(false), busy = ref(false)
const stuck = computed(() => tasks.value.filter(task => !task.effectiveApprovers.length).length)
let generation = 0, controller: AbortController | null = null

function holder(task: ReassignableTask) {
  return task.assignee ?? (task.effectiveApprovers.length ? `候选人 ${task.effectiveApprovers.join('、')}` : '没有可办理人员')
}
function cancel() { selected.value = null; targets.value = []; target.value = ''; reason.value = ''; error.value = ''; choosing.value = false }
async function load() {
  const current = ++generation
  controller?.abort(); controller = new AbortController()
  cancel(); tasks.value = []; loading.value = true
  try {
    const value = readReassignableTasks(await api.reassignableTasks(props.applicationId, props.roundNo, controller.signal))
    if (current === generation) tasks.value = value
  } catch (cause) {
    if (current === generation) error.value = (cause as ApiError)?.message || '待办责任读取失败，请重试。'
  } finally { if (current === generation) loading.value = false }
}
async function choose(task: ReassignableTask) {
  if (props.locked || busy.value || choosing.value || !task.reassignable) return
  cancel()
  const current = generation
  choosing.value = true; selected.value = task
  try {
    const value = readReassignmentTargets(await api.reassignmentTargets(props.applicationId, props.roundNo, task.taskId, controller!.signal))
    if (current === generation && selected.value?.taskId === task.taskId) targets.value = value
  } catch (cause) {
    if (current === generation) error.value = (cause as ApiError)?.message || '可改派人员读取失败，请重试。'
  } finally { if (current === generation) choosing.value = false }
}
async function execute() {
  if (props.locked || busy.value || !selected.value) return
  const current = generation
  try {
    const input = reassignmentInput(targets.value, target.value, reason.value, props.version)
    busy.value = true; error.value = ''
    await api.reassignTask(props.applicationId, props.roundNo, selected.value.taskId, input)
    if (current !== generation) return
    cancel(); emit('changed')
  } catch (cause) {
    if (current === generation) error.value = (cause as ApiError)?.code === 'CONCURRENCY_CONFLICT'
      ? '申请已被其他操作更新，请刷新申请详情后重试。' : (cause as ApiError)?.message || '改派未完成，请核对原请求结果。'
  } finally { if (current === generation) busy.value = false }
}
watch(busy, value => emit('busy', value), { flush: 'sync' })
watch([() => props.scopeKey, () => props.applicationId, () => props.roundNo, () => props.version], () => { busy.value = false; void load() }, { immediate: true, flush: 'sync' })
onUnmounted(() => { generation++; controller?.abort(); emit('busy', false) })
</script>

<template>
  <section class="reassignment" aria-label="在途待办责任" :aria-busy="loading || busy">
    <header><h3>在途待办责任</h3><button type="button" class="secondary" :disabled="loading || busy || locked" @click="load">重新读取</button></header>
    <p v-if="loading" role="status">正在读取待办责任人…</p>
    <template v-else>
      <p v-if="stuck" class="reassignment-warning" role="alert">{{ stuck }} 张待办已没有可办理人员，请改派给有效审批人。</p>
      <ul v-if="tasks.length">
        <li v-for="task in tasks" :key="task.taskId">
          <div><strong>{{ task.nodeName || task.nodeId }}</strong><span>{{ holder(task) }}<template v-if="!task.effectiveApprovers.length && task.assignee"> · 当前无法办理</template></span></div>
          <button v-if="task.reassignable" type="button" class="secondary" :disabled="locked || busy || choosing" @click="choose(task)">改派</button>
          <span v-else>项目审批名单已随提交固定</span>
        </li>
      </ul>
      <p v-else-if="!error">当前没有未完成的人工待办。</p>
      <form v-if="selected" @submit.prevent="execute">
        <h4>改派：{{ selected.nodeName || selected.nodeId }}</h4>
        <p>接手人将承担本次审批责任。处理期限和已有意见保持不变。</p>
        <p v-if="choosing" role="status">正在读取可改派人员…</p>
        <p v-else-if="!targets.length && !error">没有符合条件的审批人，请先在组织中补充人员或核对职责分离规则。</p>
        <template v-else-if="targets.length">
          <label>接手人<select v-model="target" required :disabled="locked || busy"><option value="" disabled>请选择人员</option><option v-for="user in targets" :key="user" :value="user">{{ user }}</option></select></label>
          <label>改派原因<textarea v-model="reason" required maxlength="2000" rows="3" :disabled="locked || busy" /></label>
        </template>
        <div class="reassignment-actions"><button type="button" class="secondary" :disabled="busy" @click="cancel">取消</button><button v-if="targets.length" type="submit" class="primary" :disabled="locked || busy || !target || !reason.trim()">{{ busy ? '正在改派…' : '确认改派' }}</button></div>
      </form>
      <p v-if="error" class="reassignment-error" role="alert">{{ error }}</p>
    </template>
  </section>
</template>

<style scoped>
.reassignment{margin:16px 0;padding:16px 18px;border:1px solid var(--line);border-radius:10px;background:var(--paper);font-size:12px;line-height:1.7;min-width:0}.reassignment header{display:flex;justify-content:space-between;align-items:flex-start;gap:14px}.reassignment h3{margin:0;color:var(--muted);font-size:12px;font-weight:500}.reassignment h4{margin:0;font-size:14px}.reassignment p{margin:8px 0;color:var(--muted);overflow-wrap:anywhere}.reassignment ul{list-style:none;margin:10px 0 0;padding:0}.reassignment li{display:flex;align-items:center;justify-content:space-between;gap:12px;padding:9px 0;border-bottom:1px solid var(--line)}.reassignment li div{min-width:0;overflow-wrap:anywhere}.reassignment li strong,.reassignment li div span{display:block}.reassignment li span{color:var(--muted)}.reassignment form{margin-top:14px}.reassignment label{display:block;margin-top:10px}.reassignment select,.reassignment textarea{box-sizing:border-box;display:block;width:100%;min-width:0;margin:7px 0;padding:10px;border:1px solid var(--line);border-radius:8px;background:var(--paper);color:var(--ink);font:inherit}.reassignment-actions{display:flex;flex-wrap:wrap;gap:10px;margin-top:12px}.reassignment .reassignment-warning,.reassignment .reassignment-error{color:var(--red)}
@media(max-width:650px){.reassignment{padding:14px}.reassignment li{flex-wrap:wrap}}
</style>
