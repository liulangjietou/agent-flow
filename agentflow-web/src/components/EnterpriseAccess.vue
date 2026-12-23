<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { api, type ApiError } from '../api'
import { accessCapabilities, accessStates, localTime, type AccessItem, type AccessSection, type AccessStatus } from '../enterpriseAccess'
import type { WorkspacePage } from '../workspaceNavigation'
import AuditRetention from './AuditRetention.vue'
import LocalAccounts from './LocalAccounts.vue'
import OidcProviders from './OidcProviders.vue'

/** 企业接入状态与维护入口；状态只来自配置和真实运行记录。@author owlzhangfq@gmail.com */
const props = defineProps<{ scopeKey: string; username: string; refreshVersion: number; locked: boolean }>()
const emit = defineEmits<{ open: [page: WorkspacePage] }>()
const sections: { id: AccessSection; label: string }[] = [{ id: 'accounts', label: '成员账号' }, { id: 'oidc', label: '企业身份源' }, { id: 'retention', label: '审计归档' }]
const status = ref<AccessStatus | null>(null), loading = ref(false), error = ref(''), section = ref<AccessSection>('accounts')
let generation = 0, active: AbortController | null = null
async function load() {
  active?.abort()
  const request = ++generation, controller = new AbortController()
  active = controller; loading.value = true; error.value = ''
  try { const value = await api.accessStatus(controller.signal); if (request === generation) status.value = value }
  catch (cause) { if (request === generation) { status.value = null; error.value = (cause as ApiError)?.message ?? '接入状态读取失败，请重试。' } }
  finally { if (request === generation) loading.value = false }
}
function fix(item: AccessItem) {
  const target = accessCapabilities[item.capability]!
  if (target.section) section.value = target.section
  else if (target.page) emit('open', target.page)
}
watch(() => props.scopeKey, () => { generation++; active?.abort(); status.value = null; void load() }, { immediate: true, flush: 'sync' })
watch(() => props.refreshVersion, () => void load())
onBeforeUnmount(() => { generation++; active?.abort() })
</script>

<template>
  <section class="content enterprise-access" aria-label="企业接入">
    <div class="page-heading"><div><small class="eyebrow">管理与集成</small><h1>企业接入</h1><p>查看登录、模型、通知和归档是否真正可用，并维护本租户的成员账号。</p></div><button class="secondary" type="button" :disabled="loading" @click="load">{{ loading ? '正在读取…' : '重新读取' }}</button></div>
    <p class="access-help">“联调已验证”只依据真实登录、模型调用和消息投递的记录。本页不会替你登录、调用模型或发送消息。</p>
    <p v-if="error" class="access-error" role="alert">{{ error }}</p>
    <ul v-if="status" class="access-cards" aria-label="接入状态">
      <li v-for="item in status.items" :key="item.capability" class="panel" :data-state="item.state">
        <div class="access-title"><h2>{{ accessCapabilities[item.capability]!.label }}</h2><strong>{{ accessStates[item.state] }}</strong></div>
        <p>{{ item.message }}</p>
        <p v-if="item.lastSucceededAt" class="access-help">{{ accessCapabilities[item.capability]!.evidence }}成功：{{ localTime(item.lastSucceededAt) }}</p>
        <p v-if="item.lastFailedAt" class="access-help">{{ accessCapabilities[item.capability]!.evidence }}失败：{{ localTime(item.lastFailedAt) }}</p>
        <details v-if="item.targets.length"><summary>用途与目标（{{ item.targets.length }}）</summary><ul><li v-for="target in item.targets" :key="target.purpose">{{ target.purpose === 'default' ? '默认' : target.purpose }}：{{ target.providerId }} / {{ target.model }}，{{ target.host }}</li></ul></details>
        <p v-if="item.state !== 'VERIFIED'" class="access-help">{{ accessCapabilities[item.capability]!.guide }}</p>
        <button v-if="accessCapabilities[item.capability]!.action" class="quiet" type="button" @click="fix(item)">{{ accessCapabilities[item.capability]!.action }}</button>
      </li>
    </ul>
    <p v-if="status" class="access-help">读取时间：{{ localTime(status.checkedAt) }}</p>
    <nav class="access-tabs" aria-label="接入维护"><button v-for="entry in sections" :key="entry.id" type="button" :aria-pressed="section === entry.id" @click="section = entry.id">{{ entry.label }}</button></nav>
    <LocalAccounts v-if="section === 'accounts'" :scope-key="scopeKey" :username="username" :refresh-version="refreshVersion" :locked="locked" @changed="load" />
    <OidcProviders v-else-if="section === 'oidc'" :scope-key="scopeKey" :status="status" :refresh-version="refreshVersion" :locked="locked" @changed="load" />
    <AuditRetention v-else :scope-key="scopeKey" :refresh-version="refreshVersion" :locked="locked" @changed="load" />
  </section>
</template>

<style scoped>
.enterprise-access{font-size:13px;line-height:1.75}.access-help{font-size:12px;color:var(--muted);margin:0 0 6px}.access-error{font-size:12px;color:var(--red)}
.access-cards{list-style:none;margin:16px 0;padding:0;display:grid;grid-template-columns:repeat(auto-fit,minmax(min(280px,100%),1fr));gap:14px}.access-cards>li{padding:18px;min-width:0;overflow-wrap:anywhere}.access-cards p{margin:0 0 6px}.access-cards ul{margin:6px 0;padding-left:18px;font-size:12px}.access-cards summary{font-size:12px;cursor:pointer}
.access-title{display:flex;justify-content:space-between;align-items:baseline;gap:10px;margin-bottom:8px}.access-title h2{font-size:15px;margin:0}.access-title strong{font-size:12px;color:var(--muted);white-space:nowrap}[data-state=VERIFIED] .access-title strong{color:var(--teal)}[data-state=FAILED] .access-title strong{color:var(--red)}
.access-tabs{display:flex;gap:8px;flex-wrap:wrap;border-bottom:1px solid var(--line);margin:22px 0 4px;padding-bottom:12px}.access-tabs button{border:1px solid transparent;border-radius:8px;padding:8px 14px;min-height:40px;font-size:13px}.access-tabs button[aria-pressed=true]{border-color:var(--teal);color:var(--teal)}
</style>
