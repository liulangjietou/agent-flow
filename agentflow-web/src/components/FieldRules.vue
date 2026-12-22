<script setup lang="ts">
import { computed } from 'vue'
import ConditionEditor from './ConditionEditor.vue'
import { calculationOperations, calculationSources, type FieldCalculation } from '../formRules'
import type { FormField } from '../formSchema'

/** 字段的显示条件和自动计算；只提供排在前面的字段。@author owlzhangfq@gmail.com */
const props = defineProps<{ field: FormField; earlier: FormField[]; order: number; column?: boolean; disabled: boolean; errors: Record<string, string> }>()
const emit = defineEmits<{ beforeChange: []; change: [patch: { visibleWhen?: string; calculation?: FieldCalculation }] }>()
const calculation = computed(() => props.field.calculation ?? null)
const sources = computed(() => calculationSources(props.earlier, calculation.value?.operation ?? 'SUM'))
const conditionSchema = computed(() => ({ schemaVersion: 3 as const, fields: props.earlier }))
const available = computed(() => calculationOperations.filter(item => calculationSources(props.earlier, item.value).length >= (item.value === 'SUM' ? 1 : 2) || item.value === calculation.value?.operation))
function patchCalculation(next: FieldCalculation | undefined) {
  if (props.disabled) return
  emit('beforeChange'); emit('change', { visibleWhen: props.field.visibleWhen ?? undefined, calculation: next })
}
function chooseOperation(event: Event) {
  const operation = (event.target as HTMLSelectElement).value as FieldCalculation['operation'] | ''
  if (!operation) return patchCalculation(undefined)
  const options = calculationSources(props.earlier, operation)
  const kept = calculation.value?.operands.filter(operand => options.some(source => source.value === operand)) ?? []
  const count = operation === 'SUM' ? 1 : 2
  const operands = [...kept, ...options.map(source => source.value).filter(value => !kept.includes(value))].slice(0, Math.max(count, operation === 'DAYS' ? 2 : kept.length))
  patchCalculation({ operation, operands, ...(calculation.value?.scale != null ? { scale: calculation.value.scale } : {}) })
}
function chooseOperand(index: number, event: Event) {
  const value = (event.target as HTMLSelectElement).value
  if (calculation.value) patchCalculation({ ...calculation.value, operands: calculation.value.operands.map((operand, current) => current === index ? value : operand) })
}
function addOperand() {
  const next = sources.value.find(source => !calculation.value?.operands.includes(source.value))
  if (calculation.value && next) patchCalculation({ ...calculation.value, operands: [...calculation.value.operands, next.value] })
}
function removeOperand(index: number) {
  if (calculation.value) patchCalculation({ ...calculation.value, operands: calculation.value.operands.filter((_, current) => current !== index) })
}
function chooseScale(event: Event) {
  if (!calculation.value) return
  const value = (event.target as HTMLInputElement).value, { scale: _, ...rest } = calculation.value
  patchCalculation(value === '' ? rest : { ...rest, scale: Number(value) })
}
function condition(value: string) {
  if (!props.disabled) emit('change', { visibleWhen: value.trim() ? value : undefined, calculation: props.field.calculation ?? undefined })
}
function clearCondition() { if (!props.disabled) { emit('beforeChange'); condition('') } }
</script>

<template>
  <div class="field-rules">
    <div v-if="field.type === 'NUMBER'" class="calculation">
      <label>自动计算<select :value="calculation?.operation ?? ''" :disabled="disabled || (!available.length && !calculation)" :aria-label="`字段 ${order} 自动计算`" @change="chooseOperation"><option value="">不计算，由申请人填写</option><option v-for="item in available" :key="item.value" :value="item.value">{{ item.label }}</option></select></label>
      <p v-if="!available.length && !calculation" class="rule-help">在前面添加数字或日期字段后即可配置。</p>
      <template v-if="calculation">
        <div v-for="(operand, index) in calculation.operands" :key="index" class="operand"><select :value="operand" :disabled="disabled" :aria-label="`字段 ${order} 计算来源 ${index + 1}`" @change="chooseOperand(index, $event)"><option v-if="!sources.some(source => source.value === operand)" :value="operand">{{ operand }}（来源已失效）</option><option v-for="source in sources" :key="source.value" :value="source.value" :disabled="source.value !== operand && calculation.operands.includes(source.value)">{{ source.label }}</option></select><button v-if="calculation.operation !== 'DAYS'" type="button" :disabled="disabled" :aria-label="`移除计算来源 ${index + 1}`" @click="removeOperand(index)">×</button></div>
        <button v-if="calculation.operation !== 'DAYS' || calculation.operands.length < 2" type="button" class="add-operand" :disabled="disabled || calculation.operands.length >= Math.min(20, sources.length)" @click="addOperand">＋ 添加来源</button>
        <label v-if="calculation.operation !== 'DAYS'">保留小数位<input type="number" min="0" max="18" :value="calculation.scale ?? ''" :disabled="disabled" placeholder="不舍入" :aria-label="`字段 ${order} 保留小数位`" @change="chooseScale" /></label>
        <p class="rule-help">申请人不能修改结果，保存时由服务端重新计算。{{ calculation.operation === 'SUM' ? '未填写的来源不计入合计。' : '任一来源未填写时没有结果。' }}</p>
      </template>
      <p v-if="errors.calculation" class="config-error" role="alert">{{ errors.calculation }}</p>
    </div>
    <details v-if="!column" :open="!!field.visibleWhen">
      <summary>显示条件{{ field.visibleWhen ? '（已设置）' : '' }}</summary>
      <p class="rule-help">满足条件时才显示并要求填写；不满足时已填内容会被清除。</p>
      <template v-if="earlier.length"><ConditionEditor :model-value="field.visibleWhen ?? ''" :form-schema="conditionSchema" :language-version="2" :disabled="disabled" @before-change="emit('beforeChange')" @update:model-value="condition" /><button v-if="field.visibleWhen" type="button" class="secondary" :disabled="disabled" @click="clearCondition">始终显示</button></template>
      <p v-else class="rule-help">条件只能引用排在前面的字段，请先调整字段顺序。</p>
      <p v-if="errors.visibleWhen" class="config-error" role="alert">{{ errors.visibleWhen }}</p>
    </details>
  </div>
</template>

<style scoped>
.field-rules{border-top:1px solid var(--line);margin:14px 0;padding-top:12px;font-size:12px}.field-rules label{display:block;font-size:11px;color:var(--muted);margin-bottom:10px}.field-rules select,.field-rules input{display:block;width:100%;min-width:0;border:1px solid var(--line);border-radius:7px;padding:9px 10px;font:inherit;background:white;color:var(--ink);margin-top:6px}.operand{display:grid;grid-template-columns:1fr 24px;gap:8px;align-items:center;margin-bottom:6px}.operand button{color:var(--red);font-size:18px}.add-operand{color:var(--deep);font-size:11px;margin:4px 0 10px}.rule-help{font-size:11px;line-height:1.7;color:var(--muted)}.config-error{color:var(--red);font-size:11px;line-height:1.7}summary{cursor:pointer}
</style>
