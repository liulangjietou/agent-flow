import type { FormField, FormSchema } from './formSchema.js'

/** 当前任务可填写的字段及现有内容；conditional 为 true 时，适用字段取决于内容，修改后要重新预览。@author owlzhangfq@gmail.com */
export interface TaskEditableFields { taskId: string; applicationVersion: number; formSchema: FormSchema; values: Record<string, unknown>; conditional?: boolean }
export interface TaskFieldsInput { expectedVersion: number; values: Record<string, unknown> }
export interface TaskFieldsReceipt { taskId: string; applicationId: string; applicationVersion: number; auditEventId: string }
/** 一次修改前后的内容，只含查看人可见的字段；linkedFields 是随填写自动计算的字段。升级期间旧实例不返回 nodeId 和 linkedFields。@author owlzhangfq@gmail.com */
export interface TaskFieldChange { id: string; roundNo: number; nodeId?: string; nodeName: string | null; actor: string; changedAt: string; formSchema: FormSchema; linkedFields?: string[]; before: Record<string, unknown>; after: Record<string, unknown> }

const text = (value: unknown): value is string => typeof value === 'string' && value.length > 0
const record = (value: unknown): value is Record<string, unknown> => !!value && typeof value === 'object' && !Array.isArray(value)
const schema = (value: unknown): value is FormSchema => record(value) && Array.isArray(value.fields) && value.fields.every(field => record(field) && text(field.key) && text(field.type))
const unreadable = () => ({ status: 0, code: 'RESPONSE_UNREADABLE', message: '服务器返回的字段内容或回执无法核对，请刷新后重试。' })

/** 流程没有授权任何节点编辑时，不必读取可填写字段。 */
export const hasEditableFields = (form: FormSchema | null | undefined): boolean =>
  !!form?.fields.some((field: FormField) => Object.values(field.nodeAccess ?? {}).includes('EDITABLE'))

export function readEditableFields(value: unknown, taskId: string): TaskEditableFields {
  if (!record(value) || value.taskId !== taskId || !Number.isSafeInteger(value.applicationVersion) || !schema(value.formSchema) || !record(value.values)
    || value.conditional !== undefined && typeof value.conditional !== 'boolean') throw unreadable()
  return value as unknown as TaskEditableFields
}
export function readFieldChanges(value: unknown): TaskFieldChange[] {
  if (!Array.isArray(value) || !value.every(item => record(item) && text(item.id) && Number.isSafeInteger(item.roundNo) && text(item.actor)
    && text(item.changedAt) && schema(item.formSchema) && record(item.before) && record(item.after)
    && (item.nodeId === undefined || text(item.nodeId)) && (item.linkedFields === undefined || Array.isArray(item.linkedFields) && item.linkedFields.every(text)))) throw unreadable()
  return value as TaskFieldChange[]
}
/** 只取表单内的内容：暂不适用的字段保留在本地，条件恢复后继续使用，但不展示也不提交。 */
export function shownValues(form: FormSchema, values: Record<string, unknown>): Record<string, unknown> {
  return Object.fromEntries(form.fields.filter(field => Object.prototype.hasOwnProperty.call(values, field.key)).map(field => [field.key, values[field.key]]))
}
/** 修改后不再适用、保存时会被服务端清除的原有内容。 */
export function clearedFields(before: TaskEditableFields, form: FormSchema): FormField[] {
  const shown = new Set(form.fields.map(field => field.key))
  return before.formSchema.fields.filter(field => !shown.has(field.key) && !['', 'null', '""', '[]'].includes(JSON.stringify(before.values[field.key]) ?? ''))
}
/** 只提交实际改动的字段，清空用 null 表示。 */
export function changedFields(form: FormSchema, before: Record<string, unknown>, after: Record<string, unknown>): Record<string, unknown> {
  const same = (left: unknown, right: unknown) => JSON.stringify(left ?? null) === JSON.stringify(right ?? null)
  const blank = (value: unknown) => value === undefined || value === '' ? null : value
  return Object.fromEntries(form.fields.filter(field => !same(blank(before[field.key]), blank(after[field.key]))).map(field => [field.key, blank(after[field.key])]))
}
/** 回执须对应原任务且申请版本恰好增加一次，否则保留原请求供恢复。 */
export function validateTaskFieldsReceipt(value: unknown, taskId: string, input: TaskFieldsInput) {
  if (!record(value) || value.taskId !== taskId || !text(value.applicationId) || value.applicationVersion !== input.expectedVersion + 1 || !text(value.auditEventId)) throw unreadable()
}
