<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { api, type ApiError } from '../api'
import { localTime, RETENTION_DAYS, type RetentionPreview, type RetentionStatus } from '../enterpriseAccess'

/** 审计归档：先看影响再确认执行；归档后的记录仍可检索和导出。@author owlzhangfq@gmail.com */
const props = defineProps<{ scopeKey: string; refreshVersion: number; locked: boolean }>()
const emit = defineEmits<{ changed: [] }>()
const status = ref<RetentionStatus | null>(null), preview = ref<RetentionPreview | null>(null), days = ref('')
const loading = ref(false), sending = ref(''), error = ref(''), actionError = ref(''), notice = ref('')
const blocked = computed(() => props.locked || !!sending.value)
const validDays = computed(() => /^\d+$/.test(String(days.value)) && Number(days.value) >= RETENTION_DAYS.min && Number(days.value) <= RETENTION_DAYS.max)
let generation = 0, active: AbortController | null = null
async function load() {
  active?.abort()
  const request = ++generation, controller = new AbortController()
  active = controller; loading.value = true; error.value = ''
  try {
    const value = await api.auditRetention(controller.signal)
    if (request !== generation) return
    status.value = value; if (!days.value) days.value = String(value.defaultRetentionDays)
  } catch (cause) { if (request === generation) error.value = (cause as ApiError)?.message ?? '归档状态读取失败，请重试。' }
  finally { if (request === generation) loading.value = false }
}
async function act(kind: string, action: (scope: string) => Promise<void>) {
  if (blocked.value) return
  const scope = props.scopeKey
  sending.value = kind; actionError.value = ''; notice.value = ''
  try { await action(scope) }
  catch (cause) { if (scope === props.scopeKey) actionError.value = (cause as ApiError)?.message ?? '操作没有完成，请重新读取后核对。' }
  finally { if (scope === props.scopeKey) sending.value = '' }
}
const check = () => act('preview', async scope => {
  preview.value = null
  const requested = Number(days.value), value = await api.previewRetention(requested)
  // 等待期间改过天数时丢弃结果，确认执行的必须是页面上这份影响。
  if (scope === props.scopeKey && requested === Number(days.value)) preview.value = value
})
const run = () => act('run', async scope => {
  const value = await api.runRetention(preview.value!.retentionDays)
  if (scope !== props.scopeKey) return
  preview.value = null; notice.value = `已归档 ${value.archivedCount} 条审计记录。`; emit('changed'); await load()
})
watch(days, () => { preview.value = null }, { flush: 'sync' })
watch(() => props.scopeKey, () => { generation++; active?.abort(); status.value = null; days.value = ''; preview.value = null; sending.value = ''; actionError.value = ''; notice.value = ''; void load() }, { immediate: true, flush: 'sync' })
watch(() => props.refreshVersion, () => { if (!sending.value) void load() })
onBeforeUnmount(() => { generation++; active?.abort() })
</script>

<template>
  <section class="audit-retention" aria-label="审计归档">
    <p v-if="loading && !status" class="retention-help" role="status">正在读取…</p>
    <p v-if="error" class="retention-error" role="alert">{{ error }} <button type="button" class="quiet" @click="load">重试</button></p>
    <template v-if="status">
      <section class="panel" aria-label="归档设置">
        <h3>归档设置</h3>
        <p>{{ status.scheduledEnabled ? '定时归档已启用' : '定时归档没有启用' }}，默认保留 {{ status.defaultRetentionDays }} 天。本租户已归档 {{ status.archivedTotal }} 条。</p>
        <p class="retention-help">归档把超过保留期的审计记录移到归档表，不会删除。操作审计的查询、导出和统计仍包含这些记录。在审申请和预算复核引用的记录不会归档。</p>
        <form aria-label="手动归档" @submit.prevent="check">
          <label>保留天数（{{ RETENTION_DAYS.min }} 至 {{ RETENTION_DAYS.max }}）<input v-model="days" type="number" :min="RETENTION_DAYS.min" :max="RETENTION_DAYS.max" step="1" :disabled="blocked" required /></label>
          <button class="secondary" :disabled="blocked || !validDays">{{ sending === 'preview' ? '正在统计…' : '查看影响' }}</button>
        </form>
        <div v-if="preview" class="retention-preview" role="status">
          <p>{{ localTime(preview.cutoffAt) }} 之前的记录，有 {{ preview.eligibleCount }} 条可以归档。<template v-if="preview.more">超过单次上限，需要分几次执行。</template></p>
          <button v-if="preview.eligibleCount" type="button" class="primary" :disabled="blocked" @click="run">{{ sending === 'run' ? '正在归档…' : '确认归档' }}</button>
          <p class="retention-help">执行时按当时的时间重新计算，数量可能略有变化。归档后不能在页面上移回。</p>
        </div>
        <p v-if="actionError" class="retention-error" role="alert">{{ actionError }}</p><p v-if="notice" class="retention-help" role="status">{{ notice }}</p>
      </section>
      <section class="panel" aria-label="执行记录">
        <h3>最近执行记录</h3>
        <p v-if="!status.recentRuns.length" class="retention-help">还没有执行过手动归档。</p>
        <div v-else class="retention-table"><table><thead><tr><th>执行时间</th><th>归档早于</th><th>条数</th><th>执行人</th></tr></thead><tbody><tr v-for="row in status.recentRuns" :key="row.runId"><td>{{ localTime(row.executedAt) }}</td><td>{{ localTime(row.cutoffAt) }}</td><td>{{ row.archivedCount }}</td><td>{{ row.triggeredBy }}</td></tr></tbody></table></div>
      </section>
    </template>
  </section>
</template>

<style scoped>
.audit-retention .panel{padding:22px;margin:16px 0}.audit-retention h3{margin:0 0 12px;font-size:16px}.audit-retention form{display:flex;flex-wrap:wrap;gap:12px;align-items:end;margin:14px 0}.audit-retention label{display:grid;gap:7px;font-size:12px}.retention-help{font-size:12px;color:var(--muted);margin:6px 0}.retention-error{font-size:12px;color:var(--red);margin:6px 0}.retention-preview{border:1px solid var(--line);border-radius:8px;padding:13px 15px}.retention-table{overflow-x:auto}.retention-table table{width:100%;border-collapse:collapse;font-size:12px}.retention-table th,.retention-table td{text-align:left;padding:9px 10px;border-bottom:1px solid var(--line);white-space:nowrap}.retention-table th{color:var(--muted);font-weight:500}@media(max-width:620px){.audit-retention .panel{padding:17px 15px}}
</style>
