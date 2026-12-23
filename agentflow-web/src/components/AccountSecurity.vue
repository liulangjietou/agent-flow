<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { api, type ApiError } from '../api'
import { MFA_SECRET_VISIBLE_MS, newPasswordError, totpDigits, validTotp, type MfaEnrollment, type OwnAccount } from '../enterpriseAccess'

/** 本人修改口令和多因素认证。密钥只留在本组件内存中，离开、切换账号或超时即清除。@author owlzhangfq@gmail.com */
const props = defineProps<{ scopeKey: string; refreshVersion: number; locked: boolean }>()
const emit = defineEmits<{ 'password-changed': [] }>()
const own = ref<OwnAccount | null>(null), loading = ref(false), error = ref('')
const sending = ref(''), actionError = ref(''), notice = ref('')
const password = reactive({ current: '', next: '', repeated: '' }), disabling = reactive({ password: '', code: '' })
const enrollment = ref<MfaEnrollment | null>(null), code = ref('')
const blocked = computed(() => props.locked || !!sending.value)
const passwordError = computed(() => password.next || password.repeated ? newPasswordError(password.next, password.repeated) : '')
const grouped = computed(() => enrollment.value?.secret.match(/.{1,4}/g)?.join(' ') ?? '')
let generation = 0, active: AbortController | null = null, expiry: ReturnType<typeof setTimeout> | undefined

function forgetSecret() { clearTimeout(expiry); enrollment.value = null; code.value = '' }
function clearInputs() { Object.assign(password, { current: '', next: '', repeated: '' }); Object.assign(disabling, { password: '', code: '' }); forgetSecret() }
async function load() {
  active?.abort()
  const request = ++generation, controller = new AbortController()
  active = controller; loading.value = true; error.value = ''
  try { const value = await api.ownAccount(controller.signal); if (request === generation) own.value = value }
  catch (cause) { if (request === generation) error.value = (cause as ApiError)?.message ?? '账号安全设置读取失败，请重试。' }
  finally { if (request === generation) loading.value = false }
}
async function run(kind: string, action: () => Promise<void>) {
  if (blocked.value) return
  const scope = props.scopeKey
  sending.value = kind; actionError.value = ''; notice.value = ''
  try { await action() }
  catch (cause) { if (scope === props.scopeKey) actionError.value = (cause as ApiError)?.message ?? '操作没有完成，请重试。' }
  finally { if (scope === props.scopeKey) sending.value = '' }
}
const changePassword = () => run('password', async () => {
  if (newPasswordError(password.next, password.repeated)) return
  const scope = props.scopeKey
  await api.changeOwnPassword({ currentPassword: password.current, newPassword: password.next })
  if (scope !== props.scopeKey) return
  clearInputs(); emit('password-changed')
})
const enroll = () => run('enroll', async () => {
  const scope = props.scopeKey, value = await api.enrollMfa()
  if (scope !== props.scopeKey || closed) return
  forgetSecret(); enrollment.value = value
  expiry = setTimeout(() => { forgetSecret(); notice.value = '绑定已超时，密钥已从页面清除，请重新开始。' }, MFA_SECRET_VISIBLE_MS)
})
const enable = () => run('enable', async () => {
  const scope = props.scopeKey, account = await api.enableMfa(totpDigits(code.value))
  if (scope !== props.scopeKey) return
  forgetSecret(); own.value = { local: true, account }; notice.value = '多因素认证已启用，下次登录需要输入动态码。'
})
const disable = () => run('disable', async () => {
  const scope = props.scopeKey, account = await api.disableMfa({ currentPassword: disabling.password, totpCode: totpDigits(disabling.code) })
  if (scope !== props.scopeKey) return
  clearInputs(); own.value = { local: true, account }; notice.value = '多因素认证已停用。'
})
let closed = false
watch(() => props.scopeKey, () => { generation++; active?.abort(); clearInputs(); own.value = null; sending.value = ''; actionError.value = ''; notice.value = ''; void load() }, { immediate: true, flush: 'sync' })
watch(() => props.refreshVersion, () => { if (!sending.value && !enrollment.value) void load() })
onBeforeUnmount(() => { closed = true; generation++; active?.abort(); clearInputs() })
</script>

<template>
  <section class="content account-security" aria-label="账号安全">
    <div class="page-heading"><div><small class="eyebrow">个人工作</small><h1>账号安全</h1><p>修改本人的登录口令，管理多因素认证。</p></div></div>
    <p v-if="loading && !own" class="account-help" role="status">正在读取…</p>
    <p v-if="error" class="account-error" role="alert">{{ error }} <button type="button" class="quiet" @click="load">重试</button></p>
    <p v-if="own && !own.local" class="panel account-help" role="status">你当前不是用本地账号登录，口令和多因素认证由登录服务管理，不能在这里修改。</p>
    <p v-if="actionError" class="account-error" role="alert">{{ actionError }}</p><p v-if="notice" class="account-help" role="status">{{ notice }}</p>
    <template v-if="own?.account">
      <form class="panel" aria-label="修改口令" @submit.prevent="changePassword">
        <h2>修改口令</h2>
        <fieldset :disabled="blocked">
          <label>当前口令<input v-model="password.current" type="password" autocomplete="current-password" maxlength="128" required /></label>
          <label>新口令<input v-model="password.next" type="password" autocomplete="new-password" maxlength="128" required /></label>
          <label>再次输入新口令<input v-model="password.repeated" type="password" autocomplete="new-password" maxlength="128" required /></label>
          <p class="account-help">至少 10 个字符，同时包含字母和数字。修改后，所有设备都需要用新口令重新登录。</p>
          <p v-if="passwordError" class="account-error">{{ passwordError }}</p>
          <button class="primary" :disabled="!password.current || !password.next || !!passwordError">{{ sending === 'password' ? '正在修改…' : '修改口令' }}</button>
        </fieldset>
      </form>
      <section class="panel" aria-label="多因素认证">
        <h2>多因素认证</h2>
        <p class="account-help">{{ own.account.mfaEnabled ? '已启用。登录时除口令外还需要验证器中的 6 位动态码。' : '未启用。启用后，登录时除口令外还需要验证器中的 6 位动态码。' }}</p>
        <form v-if="own.account.mfaEnabled" aria-label="停用多因素认证" @submit.prevent="disable">
          <fieldset :disabled="blocked">
            <label>当前口令<input v-model="disabling.password" type="password" autocomplete="current-password" maxlength="128" required /></label>
            <label>动态码<input v-model="disabling.code" inputmode="numeric" autocomplete="one-time-code" maxlength="16" required /></label>
            <p class="account-help">停用后只凭口令就能登录。更换验证器时，先停用再重新绑定。</p>
            <button class="secondary" :disabled="!disabling.password || !validTotp(disabling.code)">{{ sending === 'disable' ? '正在停用…' : '停用多因素认证' }}</button>
          </fieldset>
        </form>
        <form v-else-if="enrollment" aria-label="验证动态码" @submit.prevent="enable">
          <fieldset :disabled="blocked">
            <p class="account-help">在验证器中选择手动输入密钥，类型选“基于时间”。密钥 5 分钟后从页面清除，请不要截图或发给他人。</p>
            <code class="account-secret" aria-label="绑定密钥">{{ grouped }}</code>
            <a :href="enrollment.otpauthUri">在本机验证器中打开</a>
            <label>验证器显示的 6 位动态码<input v-model="code" inputmode="numeric" autocomplete="one-time-code" maxlength="16" required /></label>
            <div class="account-actions"><button class="primary" :disabled="!validTotp(code)">{{ sending === 'enable' ? '正在验证…' : '验证并启用' }}</button><button type="button" class="secondary" @click="forgetSecret">取消绑定</button></div>
          </fieldset>
        </form>
        <button v-else type="button" class="primary" :disabled="blocked" @click="enroll">{{ sending === 'enroll' ? '正在生成…' : '开始绑定' }}</button>
      </section>
    </template>
  </section>
</template>

<style scoped>
.account-security{font-size:13px;line-height:1.75}.account-security .panel{padding:22px;margin:18px 0}.account-security h2{font-size:18px;margin:0 0 12px}.account-security fieldset{border:0;padding:0;margin:0;min-width:0;display:grid;gap:14px;justify-items:start}.account-security label{display:grid;gap:7px;font-size:12px;width:100%;max-width:420px}.account-security input{width:100%;box-sizing:border-box}.account-help{font-size:12px;color:var(--muted);margin:0}.account-error{font-size:12px;color:var(--red);margin:0}.account-secret{font-size:16px;letter-spacing:1px;padding:12px 14px;border:1px solid var(--line);border-radius:8px;overflow-wrap:anywhere;user-select:all}.account-actions{display:flex;flex-wrap:wrap;gap:10px}.account-security section.panel>.account-help{margin-bottom:14px}
</style>
