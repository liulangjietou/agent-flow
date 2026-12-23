<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { api, type ApiError } from '../api'
import { localTime, providerEffect, type AccessStatus, type OidcProvider } from '../enterpriseAccess'

/** 维护已保存的企业身份源；保存不切换当前登录方式，密钥只写不读。@author owlzhangfq@gmail.com */
const props = defineProps<{ scopeKey: string; status: AccessStatus | null; refreshVersion: number; locked: boolean }>()
const emit = defineEmits<{ changed: [] }>()
const rows = ref<OidcProvider[]>([]), loaded = ref(false), loading = ref(false), sending = ref(false), error = ref(''), actionError = ref(''), notice = ref(''), removing = ref('')
const empty = () => ({ id: '', version: 0, providerKey: '', displayName: '', issuerUri: '', clientId: '', clientSecret: '', scopes: 'openid profile email', enabled: true })
const form = reactive(empty())
const blocked = computed(() => props.locked || sending.value)
const inputError = computed(() => {
  if (!form.id && rows.value.some(row => row.providerKey === form.providerKey.trim())) return '这个标识已经存在，请在下方修改原配置。'
  if (form.issuerUri && !form.issuerUri.trim().startsWith('https://')) return '身份源地址必须以 https:// 开头。'
  return ''
})
let generation = 0, active: AbortController | null = null
function reset() { Object.assign(form, empty()) }
function edit(row: OidcProvider) { removing.value = ''; Object.assign(form, { ...row, clientSecret: '' }) }
async function load() {
  active?.abort()
  const request = ++generation, controller = new AbortController()
  active = controller; loading.value = true; error.value = ''
  try { const value = await api.oidcProviders(controller.signal); if (request === generation) { rows.value = value; loaded.value = true } }
  catch (cause) { if (request === generation) error.value = (cause as ApiError)?.message ?? '身份源读取失败，请重试。' }
  finally { if (request === generation) loading.value = false }
}
async function submit(action: () => Promise<unknown>, done: string) {
  if (blocked.value) return
  const scope = props.scopeKey
  sending.value = true; actionError.value = ''; notice.value = ''
  try {
    await action()
    if (scope !== props.scopeKey) return
    reset(); removing.value = ''; notice.value = done; emit('changed'); await load()
  } catch (cause) { if (scope === props.scopeKey) actionError.value = (cause as ApiError)?.message ?? '操作没有完成，请重新读取后核对。' }
  finally { if (scope === props.scopeKey) sending.value = false }
}
const save = () => inputError.value ? undefined : submit(() => api.saveOidcProvider({ providerKey: form.providerKey.trim(), displayName: form.displayName.trim(), issuerUri: form.issuerUri.trim(), clientId: form.clientId.trim(), scopes: form.scopes.trim(), enabled: form.enabled,
  ...(form.clientSecret ? { clientSecret: form.clientSecret } : {}), ...(form.id ? { expectedVersion: form.version } : {}) }), '身份源已保存，当前登录方式没有变化。')
const remove = (row: OidcProvider) => submit(() => api.deleteOidcProvider(row.id), '身份源已删除，当前登录方式没有变化。')
watch(() => props.scopeKey, () => { generation++; active?.abort(); rows.value = []; loaded.value = false; sending.value = false; reset(); removing.value = ''; actionError.value = ''; notice.value = ''; void load() }, { immediate: true, flush: 'sync' })
watch(() => props.refreshVersion, () => { if (!sending.value) void load() })
onBeforeUnmount(() => { generation++; active?.abort(); reset() })
</script>

<template>
  <section class="oidc-providers" aria-label="企业身份源">
    <p class="panel oidc-help" role="note">{{ status?.activeIssuer ? `当前登录使用部署配置的 ${status.activeIssuer}。` : '当前没有启用企业登录。' }}这里保存的身份源只作登记，不会切换当前登录。要启用或更换企业登录，请由部署管理员修改部署配置并重启服务，步骤见 docs/enterprise-oidc.md。</p>
    <form class="panel" aria-label="保存身份源" @submit.prevent="save">
      <h3>{{ form.id ? '修改身份源' : '登记身份源' }}</h3>
      <fieldset :disabled="blocked">
        <div class="oidc-pair"><label>标识<input v-model="form.providerKey" :disabled="!!form.id" autocomplete="off" pattern="[a-z0-9][a-z0-9_\-]{1,63}" title="2 至 64 位小写字母、数字、下划线或连字符" required /></label><label>名称<input v-model="form.displayName" autocomplete="off" maxlength="128" required /></label></div>
        <div class="oidc-pair"><label>身份源地址<input v-model="form.issuerUri" autocomplete="off" maxlength="512" placeholder="https://" required /></label><label>客户端标识<input v-model="form.clientId" autocomplete="off" maxlength="256" required /></label></div>
        <div class="oidc-pair"><label>客户端密钥<input v-model="form.clientSecret" type="password" autocomplete="new-password" maxlength="1024" :required="!form.id" :placeholder="form.id ? '留空表示不修改' : ''" /></label><label>授权范围<input v-model="form.scopes" autocomplete="off" maxlength="512" required /></label></div>
        <label class="oidc-check"><input type="checkbox" :checked="form.enabled" @change="form.enabled = !form.enabled" />标记为启用</label>
        <p v-if="inputError" class="oidc-error">{{ inputError }}</p>
        <div class="oidc-actions"><button class="primary" :disabled="!!inputError">{{ sending ? '正在保存…' : '保存' }}</button><button v-if="form.id" type="button" class="secondary" @click="reset">取消修改</button></div>
      </fieldset>
    </form>
    <p v-if="actionError" class="oidc-error" role="alert">{{ actionError }}</p><p v-if="notice" class="oidc-help" role="status">{{ notice }}</p>
    <section class="panel" aria-label="已保存的身份源">
      <h3>已保存的身份源</h3>
      <p v-if="loading && !loaded" class="oidc-help" role="status">正在读取…</p>
      <p v-if="error" class="oidc-error" role="alert">{{ error }} <button type="button" class="quiet" @click="load">重试</button></p>
      <p v-if="loaded && !rows.length" class="oidc-help">还没有保存身份源。</p>
      <article v-for="row in rows" :key="row.id">
        <strong>{{ row.displayName }}</strong>（{{ row.providerKey }}）<span class="oidc-help"> {{ providerEffect(row, status) }}</span>
        <p>{{ row.issuerUri }}，客户端 {{ row.clientId }}，密钥{{ row.clientSecretConfigured ? '已保存' : '未保存' }}，标记为{{ row.enabled ? '启用' : '停用' }}</p>
        <p class="oidc-help">{{ row.updatedBy }} 更新于 {{ localTime(row.updatedAt) }}</p>
        <div class="oidc-actions"><button type="button" class="secondary" :disabled="blocked" @click="edit(row)">修改</button><button v-if="removing !== row.id" type="button" class="secondary" :disabled="blocked" @click="removing = row.id">删除</button>
          <template v-else><span>删除后密钥不能恢复。</span><button type="button" class="primary" :disabled="blocked" @click="remove(row)">确认删除</button><button type="button" class="secondary" @click="removing = ''">取消</button></template></div>
      </article>
    </section>
  </section>
</template>

<style scoped>
.oidc-providers .panel{padding:22px;margin:16px 0}.oidc-providers h3{margin:0 0 12px;font-size:16px}.oidc-providers fieldset{border:0;padding:0;margin:0;min-width:0;display:grid;gap:14px;justify-items:start}.oidc-providers label{display:grid;gap:7px;font-size:12px;min-width:0}.oidc-providers input:not([type=checkbox]){width:100%;box-sizing:border-box}.oidc-pair{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:14px;width:100%}.oidc-providers .oidc-check{display:flex;align-items:center;gap:8px}.oidc-help{font-size:12px;color:var(--muted)}.oidc-error{font-size:12px;color:var(--red);margin:4px 0}.oidc-providers article{padding:14px 0;border-bottom:1px solid var(--line);overflow-wrap:anywhere}.oidc-providers article p{margin:5px 0}.oidc-actions{display:flex;flex-wrap:wrap;gap:8px;align-items:center;font-size:12px}@media(max-width:620px){.oidc-pair{grid-template-columns:minmax(0,1fr)}.oidc-providers .panel{padding:17px 15px}}
</style>
