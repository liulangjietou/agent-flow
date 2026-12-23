import type { SubmissionRound } from './api'
import type { FormField, FormSchema } from './formSchema.js'
import { displayValue, sameSubmittedValue } from './roundComparison.js'
import type { TaskFieldChange } from './taskFields.js'

/** 申请当前保存的内容，已按查看人的当前权限处理。@author owlzhangfq@gmail.com */
export interface CurrentContent { roundNo: number; payload: Record<string, unknown>; formSchema: FormSchema | null }
/** 一个字段在一轮中的一步；没有读到的来源不补写。@author owlzhangfq@gmail.com */
export interface FieldStep { kind: 'SUBMITTED' | 'SAVED' | 'RESUBMITTED' | 'CURRENT'; roundNo: number; actor?: string; nodeName?: string | null; at?: string; text: string; cleared: boolean; linked: boolean }
/** @author owlzhangfq@gmail.com */
export interface FieldEvolution { roundNo: number; key: string; label: string; steps: FieldStep[] }
/** 一个审批节点；同名节点以标识区分。@author owlzhangfq@gmail.com */
export interface ChangeNode { id: string; name: string }

const has = (values: Record<string, unknown>, key: string) => Object.prototype.hasOwnProperty.call(values, key)
const blank = (value: unknown) => value === undefined || value === null || value === '' || Array.isArray(value) && value.length === 0
/** 修改前有内容、修改后为空才算清空。 */
export const cleared = (change: TaskFieldChange, key: string) => blank(change.after[key]) && !blank(change.before[key])
export const linked = (change: TaskFieldChange, key: string) => change.linkedFields?.includes(key) ?? false
/** 只列出查看人能看到的保存所在的节点。 */
export function changeNodes(changes: TaskFieldChange[]): ChangeNode[] {
  const nodes = new Map<string, string>()
  for (const change of changes) if (change.nodeId) nodes.set(change.nodeId, change.nodeName ?? '审批节点')
  return [...nodes].map(([id, name]) => ({ id, name: [...nodes.values()].filter(other => other === name).length > 1 ? `${name}（${id}）` : name }))
}

/**
 * 按轮次和字段排列：提交原文、每次保存，再到重新提交的内容或当前内容。
 * 原文与当前内容各自按来源的权限展示；查看人看不到的内容不出现，也不提示缺少。
 */
export function fieldEvolution(changes: TaskFieldChange[], rounds: SubmissionRound[], current: CurrentContent | null): FieldEvolution[] {
  const result = new Map<string, FieldEvolution>()
  const snapshot = (roundNo: number) => rounds.find(round => round.roundNo === roundNo)
  const field = (schema: FormSchema | null | undefined, key: string) => schema?.fields.find(item => item.key === key)
  const step = (kind: FieldStep['kind'], roundNo: number, values: Record<string, unknown>, definition: FormField | undefined, key: string, extra: Partial<FieldStep> = {}): FieldStep =>
    ({ kind, roundNo, text: displayValue(has(values, key), values[key], definition).text, cleared: false, linked: false, ...extra })
  const submitted = (kind: 'SUBMITTED' | 'RESUBMITTED', roundNo: number, key: string) => {
    const round = snapshot(roundNo), definition = field(round?.formSchema, key)
    return round && definition ? [step(kind, roundNo, round.payload, definition, key, { actor: round.submittedBy, at: round.submittedAt })] : []
  }
  for (const change of changes) for (const definition of change.formSchema.fields) {
    const id = JSON.stringify([change.roundNo, definition.key])
    let row = result.get(id)
    if (!row) { row = { roundNo: change.roundNo, key: definition.key, label: definition.label, steps: submitted('SUBMITTED', change.roundNo, definition.key) }; result.set(id, row) }
    row.steps.push(step('SAVED', change.roundNo, change.after, definition, definition.key,
      { actor: change.actor, nodeName: change.nodeName, at: change.changedAt, cleared: cleared(change, definition.key), linked: linked(change, definition.key) }))
  }
  for (const row of result.values()) {
    const later = rounds.filter(round => round.roundNo > row.roundNo).map(round => round.roundNo)
    if (later.length) row.steps.push(...submitted('RESUBMITTED', Math.min(...later), row.key))
    else if (current?.roundNo === row.roundNo) {
      const definition = field(current.formSchema, row.key)
      if (definition) row.steps.push(step('CURRENT', row.roundNo, current.payload, definition, row.key))
    }
  }
  return [...result.values()].sort((a, b) => a.roundNo - b.roundNo)
}

/** 申请人在退回后改过、但尚未重新提交的内容，与最后一次保存不同。 */
export const changedAfterLastSave = (change: TaskFieldChange | undefined, current: CurrentContent | null) =>
  !!change && current?.roundNo === change.roundNo && change.formSchema.fields.some(field => current.formSchema?.fields.some(item => item.key === field.key)
    && !(blank(change.after[field.key]) && blank(current.payload[field.key])) && !sameSubmittedValue(change.after[field.key], current.payload[field.key]))
