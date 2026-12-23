<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { api, type ApiError, type StartScope } from '../api'

/** 维护流程可发起人员；按流程标识对全部版本生效。@author owlzhangfq@gmail.com */
const props = defineProps<{ definitionId: string; scopeKey: string; locked: boolean }>()
const view = ref<StartScope | null>(null), rules = ref<string[]>([]), choice = ref(''), reason = ref('')
const loading = ref(false), saving = ref(false), error = ref(''), notice = ref('')
let generation = 0, active: AbortController | null = null
const labels = computed(() => new Map(view.value?.options.map(option => [option.rule, option.label]) ?? []))
const available = computed(() => (view.value?.options ?? []).filter(option => !rules.value.includes(option.rule)))
const dirty = computed(() => view.value !== null && JSON.stringify(rules.value) !== JSON.stringify(view.value.rules))
const describe = (items: string[]) => items.length ? items.map(rule => labels.value.get(rule) ?? `${rule}（已失效）`).join('、') : '全员'
function show(value: StartScope) { view.value = value; rules.value = [...value.rules]; choice.value = ''; reason.value = '' }
async function load() {
  active?.abort()
  const request = ++generation, controller = new AbortController()
  active = controller; view.value = null; rules.value = []; error.value = ''; notice.value = ''; loading.value = true
  try {
    const value = await api.definitionStartScope(props.definitionId, controller.signal)
    if (request === generation) show(value)
  } catch (cause) { if (request === generation) error.value = (cause as ApiError)?.message ?? '发起范围读取失败，请重试。' }
  finally { if (request === generation) loading.value = false }
}
function add() { if (choice.value && !rules.value.includes(choice.value)) rules.value.push(choice.value); choice.value = '' }
function remove(rule: string) { rules.value = rules.value.filter(item => item !== rule) }
async function save() {
  if (!view.value || !dirty.value || saving.value || props.locked) return
  if (!reason.value.trim()) { error.value = '请填写调整说明。'; return }
  const request = generation
  saving.value = true; error.value = ''; notice.value = ''
  try {
    const value = await api.changeDefinitionStartScope(props.definitionId, { expectedRevision: view.value.revision, rules: rules.value, reason: reason.value.trim() })
    if (request === generation) { show(value); notice.value = value.rules.length ? '已限制发起人员，对该流程全部版本生效。' : '已恢复为全员可发起。' }
  } catch (cause) { if (request === generation) error.value = (cause as ApiError)?.message ?? '发起范围没有保存，请重试。' }
  finally { saving.value = false }
}
watch(() => [props.definitionId, props.scopeKey], () => { void load() }, { immediate: true, flush: 'sync' })
onBeforeUnmount(() => { generation++; active?.abort() })
</script>

<template>
  <section class="start-scope panel" aria-label="流程发起范围">
    <div class="scope-heading"><div><p class="eyebrow">START SCOPE</p><h3>谁可以发起</h3></div><strong v-if="view">{{ view.rules.length ? '仅限指定人员' : '全员可发起' }}</strong></div>
    <p class="scope-help">按流程标识对全部版本生效。范围外的人看不到这个流程，也不能新建或首次提交；已经开始的申请可以继续办理和重提。</p>
    <p v-if="loading" role="status" class="scope-help">正在读取发起范围…</p>
    <form v-if="view" @submit.prevent="save">
      <fieldset :disabled="locked || saving">
        <ul v-if="rules.length"><li v-for="rule in rules" :key="rule"><span>{{ labels.get(rule) ?? `${rule}（已失效）` }}</span><button type="button" class="quiet" :aria-label="`移除 ${labels.get(rule) ?? rule}`" @click="remove(rule)">移除</button></li></ul>
        <p v-else class="scope-help">没有指定人员，全员可发起。</p>
        <div class="scope-add"><label>添加人员、部门、岗位或角色<select v-model="choice"><option value="">请选择</option><option v-for="option in available" :key="option.rule" :value="option.rule">{{ option.label }}</option></select></label><button type="button" class="secondary" :disabled="!choice" @click="add">添加</button></div>
        <template v-if="dirty"><label>调整说明<textarea v-model="reason" rows="2" maxlength="2000" placeholder="例如：仅财务人员使用" /></label><div class="scope-actions"><button type="button" class="secondary" @click="rules = [...view.rules]; error = ''">还原</button><button class="primary" :disabled="!reason.trim()">{{ saving ? '正在保存…' : '保存发起范围' }}</button></div></template>
      </fieldset>
    </form>
    <p v-if="notice" role="status" class="scope-help">{{ notice }}</p>
    <p v-if="error" class="scope-error" role="alert">{{ error }} <button v-if="!view" type="button" class="quiet" @click="load">重试读取</button></p>
    <details v-if="view?.history.length"><summary>最近调整</summary><ol><li v-for="item in view.history" :key="item.revision"><strong>{{ describe(item.rules) }}</strong><small>{{ item.changedBy }} · {{ new Date(item.changedAt).toLocaleString('zh-CN') }}</small><p>{{ item.reason }}</p></li></ol></details>
  </section>
</template>

<style scoped>
.start-scope{padding:22px;margin:18px 0}.scope-heading{display:flex;align-items:center;justify-content:space-between;gap:16px}.scope-heading h3{margin:6px 0;font-size:20px}.scope-heading>strong{font-size:12px;color:var(--deep);background:var(--soft);padding:7px 10px;border-radius:6px}.scope-help{font-size:12px;color:var(--muted);line-height:1.9}.start-scope fieldset{border:0;padding:0;margin:0;min-width:0}.start-scope ul,.start-scope ol{list-style:none;padding:0;margin:12px 0}.start-scope li{padding:10px 0;border-bottom:1px solid var(--line);font-size:12px;overflow-wrap:anywhere}.start-scope ul li{display:flex;align-items:center;justify-content:space-between;gap:12px}.start-scope ol small{display:block;color:var(--muted);margin-top:6px}.start-scope label{display:grid;gap:8px;font-size:12px;margin-top:12px}.scope-add,.scope-actions{display:flex;flex-wrap:wrap;gap:10px;align-items:end;margin-top:8px}.scope-add label{flex:1 1 220px;margin-top:0}.start-scope select,.start-scope textarea{width:100%;box-sizing:border-box}.start-scope button,.start-scope summary{font-size:12px}.start-scope details{margin-top:16px}.scope-error{color:var(--red);font-size:12px;line-height:1.8}
</style>
