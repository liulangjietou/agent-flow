<script setup lang="ts">
import { computed } from 'vue'
import type { Graph } from '../api'
import type { FormSchema } from '../formSchema'
import { healthLevels, healthText, type BranchSample, type HealthFinding, type HealthLevel } from '../definitionHealth'

const props = defineProps<{ findings: HealthFinding[]; samples?: BranchSample[]; graph?: Graph; formSchema?: FormSchema | null; locatable?: boolean }>()
const emit = defineEmits<{ locate: [id: string]; field: [key: string] }>()
const fieldLabel = (key: string) => props.formSchema?.fields.find(field => field.key === key)?.label
const node = (id: string) => props.graph?.nodes.find(item => item.id === id)
const edge = (id: string) => props.graph?.edges.find(item => item.id === id)
const edgeLabel = (id: string) => { const item = edge(id); return item ? `→ ${node(item.target)?.name ?? item.target}` : id }
const label = (id: string) => node(id)?.name ?? (edge(id) ? edgeLabel(id) : fieldLabel(id) ?? id)
const groups = computed(() => (Object.keys(healthLevels) as HealthLevel[]).map(level => ({ level, items: props.findings.filter(item => item.level === level) })).filter(group => group.items.length))
const gateways = computed(() => [...new Set(props.samples?.map(item => item.gatewayId) ?? [])].map(id => ({ id, items: props.samples!.filter(item => item.gatewayId === id) })))
const place = (item: HealthFinding) => [item.targetId ? label(item.targetId) : '', item.fieldKey ? fieldLabel(item.fieldKey) ?? item.fieldKey : ''].filter(Boolean).join(' · ') || '整个流程'
</script>

<template>
  <div class="definition-health">
    <section v-for="group in groups" :key="group.level" :aria-label="healthLevels[group.level]" :class="group.level.toLowerCase()">
      <h4>{{ healthLevels[group.level] }} <small>{{ group.items.length }} 项</small></h4>
      <ul>
        <li v-for="(item, index) in group.items" :key="item.rule + ':' + index">
          <p class="health-place"><strong>{{ place(item) }}</strong><code>{{ item.rule }}</code></p>
          <p>{{ healthText(item).reason }}</p>
          <p v-if="item.sampleValue != null || item.missingValue">触发示例：{{ item.fieldKey ? fieldLabel(item.fieldKey) ?? item.fieldKey : '取值' }} {{ item.missingValue ? '未填写' : '= ' + item.sampleValue }}</p>
          <p v-if="item.relatedIds.length">相关：{{ item.relatedIds.map(label).join('、') }}</p>
          <p class="health-advice">建议：{{ healthText(item).advice }}</p>
          <div v-if="locatable" class="health-actions"><button v-if="item.targetId && (node(item.targetId) || edge(item.targetId))" type="button" class="secondary" @click="emit('locate', item.targetId)">定位{{ node(item.targetId) ? '节点' : '连线' }}</button><button v-if="item.fieldKey && fieldLabel(item.fieldKey)" type="button" class="secondary" @click="emit('field', item.fieldKey)">定位字段</button></div>
        </li>
      </ul>
    </section>
    <section v-if="gateways.length" class="health-samples" aria-label="边界值走向">
      <h4>边界值走向 <small>按当前条件逐个计算，请核对等于阈值时是否符合业务规则</small></h4>
      <div v-for="gateway in gateways" :key="gateway.id" class="health-table"><table><caption>{{ label(gateway.id) }}</caption><thead><tr><th scope="col">{{ fieldLabel(gateway.items[0]!.field) ?? gateway.items[0]!.field }}</th><th scope="col">进入</th></tr></thead><tbody><tr v-for="item in gateway.items" :key="item.value ?? 'missing'"><td>{{ item.missingValue ? '未填写' : item.value }}</td><td>{{ item.edgeId ? edgeLabel(item.edgeId) : '没有分支' }}</td></tr></tbody></table></div>
    </section>
  </div>
</template>

<style scoped>
.definition-health{display:grid;gap:16px;margin-top:14px;min-width:0}.definition-health h4{margin:0 0 8px;font-size:13px}.definition-health small{color:var(--muted);font-weight:400;font-size:11px}.definition-health ul{list-style:none;margin:0;padding:0;display:grid;gap:10px}.definition-health li{padding:13px 14px;border:1px solid var(--line);border-left:3px solid #7b8a86;border-radius:8px;background:#fff;color:var(--ink);min-width:0}.definition-health .blocking li{border-left-color:#a8402f;background:#fff6f4}.definition-health .warning li{border-left-color:#b38435;background:#fffbf3}.definition-health li p{margin:0 0 5px;font-size:12px;line-height:1.8;overflow-wrap:anywhere}.health-place{display:flex;flex-wrap:wrap;gap:8px;align-items:center}.health-place code{font-size:10px;color:var(--muted)}.definition-health .health-advice{color:var(--muted)}.health-actions{display:flex;flex-wrap:wrap;gap:8px;margin-top:8px}.health-actions button{font-size:11px;padding:5px 10px}.health-samples{display:grid;gap:10px}.health-table{overflow-x:auto}.health-table table{border-collapse:collapse;font-size:12px;min-width:260px}.health-table caption{text-align:left;color:var(--muted);padding-bottom:6px}.health-table th,.health-table td{text-align:left;padding:6px 18px 6px 0;border-bottom:1px solid var(--line);font-variant-numeric:tabular-nums}
</style>
