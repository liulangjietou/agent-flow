<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { api, type ApiError } from '../api'
import { accountRoles, localTime, newPasswordError, type LocalAccount } from '../enterpriseAccess'

/** 管理员维护本租户本地账号；口令只在提交时使用，提交后立即清空。@author owlzhangfq@gmail.com */
const props = defineProps<{ scopeKey: string; username: string; refreshVersion: number; locked: boolean }>()
const emit = defineEmits<{ changed: [] }>()
const rows = ref<LocalAccount[]>([]), loaded = ref(false), loading = ref(false), sending = ref(false), error = ref(''), actionError = ref(''), notice = ref('')
const empty = () => ({ username: '', displayName: '', password: '', repeated: '', roles: ['EMPLOYEE'] })
const form = reactive(empty()), editing = reactive({ id: '', mode: '' as '' | 'roles' | 'password', roles: [] as string[], password: '', repeated: '' })
const blocked = computed(() => props.locked || sending.value)
const createError = computed(() => form.password || form.repeated ? newPasswordError(form.password, form.repeated) : '')
const resetError = computed(() => editing.password || editing.repeated ? newPasswordError(editing.password, editing.repeated) : '')
const self = (row: LocalAccount) => row.username === props.username
let generation = 0, active: AbortController | null = null
function closeEditor() { Object.assign(editing, { id: '', mode: '', roles: [], password: '', repeated: '' }) }
function edit(row: LocalAccount, mode: 'roles' | 'password') { closeEditor(); Object.assign(editing, { id: row.id, mode, roles: [...row.roles] }) }
function toggle(roles: string[], role: string) { const index = roles.indexOf(role); if (index < 0) roles.push(role); else roles.splice(index, 1) }
async function load() {
  active?.abort()
  const request = ++generation, controller = new AbortController()
  active = controller; loading.value = true; error.value = ''
  try { const value = await api.localAccounts(controller.signal); if (request === generation) { rows.value = value; loaded.value = true } }
  catch (cause) { if (request === generation) error.value = (cause as ApiError)?.message ?? '成员账号读取失败，请重试。' }
  finally { if (request === generation) loading.value = false }
}
async function submit(action: () => Promise<unknown>, done: string, reset: () => void) {
  if (blocked.value) return
  const scope = props.scopeKey
  sending.value = true; actionError.value = ''; notice.value = ''
  try {
    await action()
    if (scope !== props.scopeKey) return
    reset(); notice.value = done; emit('changed'); await load()
  } catch (cause) { if (scope === props.scopeKey) actionError.value = (cause as ApiError)?.message ?? '操作没有完成，请重新读取后核对。' }
  finally { if (scope === props.scopeKey) sending.value = false }
}
const create = () => submit(() => api.createLocalAccount({ username: form.username.trim(), displayName: form.displayName.trim(), password: form.password, roles: [...form.roles] }), '账号已创建，请把初始口令安全地告诉本人，并提醒其修改。', () => Object.assign(form, empty()))
const saveRoles = (row: LocalAccount) => submit(() => api.updateLocalAccount(row.id, { enabled: row.enabled, roles: [...editing.roles], expectedVersion: row.version }), '角色已更新，该账号需要重新登录。', closeEditor)
const setEnabled = (row: LocalAccount, enabled: boolean) => submit(() => api.updateLocalAccount(row.id, { enabled, roles: row.roles, expectedVersion: row.version }), enabled ? '账号已启用。' : '账号已停用，已登录的设备立即退出。', closeEditor)
const resetPassword = (row: LocalAccount) => submit(() => api.resetLocalPassword(row.id, { newPassword: editing.password, expectedVersion: row.version }), '口令已重置，已登录的设备立即退出。', closeEditor)
watch(() => props.scopeKey, () => { generation++; active?.abort(); rows.value = []; loaded.value = false; sending.value = false; Object.assign(form, empty()); closeEditor(); actionError.value = ''; notice.value = ''; void load() }, { immediate: true, flush: 'sync' })
watch(() => props.refreshVersion, () => { if (!sending.value) void load() })
onBeforeUnmount(() => { generation++; active?.abort(); Object.assign(form, empty()); closeEditor() })
</script>

<template>
  <section class="local-accounts" aria-label="成员账号">
    <form class="panel" aria-label="创建账号" @submit.prevent="create">
      <h3>创建账号</h3>
      <fieldset :disabled="blocked">
        <div class="account-pair"><label>用户名<input v-model="form.username" autocomplete="off" maxlength="64" required /></label><label>姓名<input v-model="form.displayName" autocomplete="off" maxlength="128" required /></label></div>
        <div class="account-pair"><label>初始口令<input v-model="form.password" type="password" autocomplete="new-password" maxlength="128" required /></label><label>再次输入<input v-model="form.repeated" type="password" autocomplete="new-password" maxlength="128" required /></label></div>
        <div class="account-roles" role="group" aria-label="角色"><label v-for="(name, role) in accountRoles" :key="role"><input type="checkbox" :checked="form.roles.includes(role)" @change="toggle(form.roles, role)" />{{ name }}</label></div>
        <p class="account-help">用户名要与“组织与人员”中的登录身份一致，按人员审批才能找到本人。</p>
        <p v-if="createError" class="account-error">{{ createError }}</p>
        <button class="primary" :disabled="!form.username.trim() || !form.displayName.trim() || !form.password || !!createError || !form.roles.length">{{ sending ? '正在保存…' : '创建账号' }}</button>
      </fieldset>
    </form>
    <p v-if="actionError" class="account-error" role="alert">{{ actionError }}</p><p v-if="notice" class="account-help" role="status">{{ notice }}</p>
    <section class="panel" aria-label="账号列表">
      <h3>本租户账号</h3>
      <p v-if="loading && !loaded" class="account-help" role="status">正在读取…</p>
      <p v-if="error" class="account-error" role="alert">{{ error }} <button type="button" class="quiet" @click="load">重试</button></p>
      <p v-if="loaded && !rows.length" class="account-help">还没有本地账号。</p>
      <article v-for="row in rows" :key="row.id">
        <div class="account-row"><div><strong>{{ row.displayName }}</strong>（{{ row.username }}）<p class="account-help">{{ row.enabled ? '在用' : '已停用' }}；{{ row.roles.map(role => accountRoles[role] ?? role).join('、') }}；多因素认证{{ row.mfaEnabled ? '已启用' : '未启用' }}；更新于 {{ localTime(row.updatedAt) }}</p></div>
          <div class="account-actions"><button type="button" class="secondary" :disabled="blocked" @click="edit(row, 'roles')">修改角色</button><button type="button" class="secondary" :disabled="blocked" @click="edit(row, 'password')">重置口令</button><button type="button" class="secondary" :disabled="blocked || self(row) && row.enabled" @click="setEnabled(row, !row.enabled)">{{ row.enabled ? '停用' : '启用' }}</button></div></div>
        <p v-if="self(row)" class="account-help">这是你自己的账号，不能停用，也不能移除平台管理员角色。</p>
        <form v-if="editing.id === row.id && editing.mode === 'roles'" aria-label="修改角色" @submit.prevent="saveRoles(row)">
          <div class="account-roles" role="group" aria-label="角色"><label v-for="(name, role) in accountRoles" :key="role"><input type="checkbox" :checked="editing.roles.includes(role)" :disabled="blocked || self(row) && role === 'ADMIN'" @change="toggle(editing.roles, role)" />{{ name }}</label></div>
          <div class="account-actions"><button class="primary" :disabled="blocked || !editing.roles.length">保存角色</button><button type="button" class="secondary" @click="closeEditor">取消</button></div>
        </form>
        <form v-if="editing.id === row.id && editing.mode === 'password'" aria-label="重置口令" @submit.prevent="resetPassword(row)">
          <div class="account-pair"><label>新口令<input v-model="editing.password" type="password" autocomplete="new-password" maxlength="128" required /></label><label>再次输入<input v-model="editing.repeated" type="password" autocomplete="new-password" maxlength="128" required /></label></div>
          <p v-if="resetError" class="account-error">{{ resetError }}</p>
          <div class="account-actions"><button class="primary" :disabled="blocked || !editing.password || !!resetError">重置口令</button><button type="button" class="secondary" @click="closeEditor">取消</button></div>
        </form>
      </article>
    </section>
  </section>
</template>

<style scoped>
.local-accounts .panel{padding:22px;margin:16px 0}.local-accounts h3{margin:0 0 12px;font-size:16px}.local-accounts fieldset{border:0;padding:0;margin:0;min-width:0;display:grid;gap:14px;justify-items:start}.local-accounts label{display:grid;gap:7px;font-size:12px;min-width:0}.local-accounts input:not([type=checkbox]){width:100%;box-sizing:border-box}.account-pair{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:14px;width:100%}.account-roles{display:flex;flex-wrap:wrap;gap:8px 18px}.account-roles label{display:flex;align-items:center;gap:7px}.account-help{font-size:12px;color:var(--muted);margin:4px 0}.account-error{font-size:12px;color:var(--red);margin:4px 0}.local-accounts article{padding:14px 0;border-bottom:1px solid var(--line);overflow-wrap:anywhere}.local-accounts article form{display:grid;gap:12px;margin-top:12px}.account-row{display:flex;flex-wrap:wrap;justify-content:space-between;gap:12px}.account-actions{display:flex;flex-wrap:wrap;gap:8px;align-items:center}@media(max-width:620px){.account-pair{grid-template-columns:minmax(0,1fr)}.local-accounts .panel{padding:17px 15px}}
</style>
