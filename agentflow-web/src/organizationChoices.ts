import { api } from './api.js'

/** 表单可选的人员或部门，只含名称，不含登录账号。@author owlzhangfq@gmail.com */
export interface OrganizationChoice { id: string; kind: 'PERSON' | 'DEPARTMENT'; label: string; detail: string | null; active: boolean }

const text = (value: unknown): value is string => typeof value === 'string' && value.length > 0
export function readChoices(value: unknown, kind: OrganizationChoice['kind']): OrganizationChoice[] {
  if (!Array.isArray(value) || !value.every(item => item && text(item.id) && item.kind === kind && text(item.label) && (item.detail === null || text(item.detail)) && typeof item.active === 'boolean'))
    throw { status: 0, code: 'RESPONSE_UNREADABLE', message: '组织目录返回的内容无法核对，请重试。' }
  return value as OrganizationChoice[]
}
export const choiceLabel = (choice: OrganizationChoice) => choice.label + (choice.detail ? ` · ${choice.detail}` : '') + (choice.active ? '' : '（已停用）')

type Waiting = { id: string; resolve: (choice: OrganizationChoice | null) => void; reject: (cause: unknown) => void }
const waiting: Record<OrganizationChoice['kind'], Waiting[]> = { PERSON: [], DEPARTMENT: [] }
/** 同一次渲染中的名称合并读取；不保留结果，切换账号后不会显示旧租户的名称。 */
export function choiceName(kind: OrganizationChoice['kind'], id: string): Promise<OrganizationChoice | null> {
  return new Promise((resolve, reject) => {
    if (waiting[kind].push({ id, resolve, reject }) === 1) queueMicrotask(() => void flush(kind))
  })
}
async function flush(kind: OrganizationChoice['kind']) {
  const batch = waiting[kind].splice(0), ids = [...new Set(batch.map(item => item.id))]
  for (let offset = 0; offset < ids.length; offset += 100) {
    const part = ids.slice(offset, offset + 100), requests = batch.filter(item => part.includes(item.id))
    try {
      const found = readChoices(await api.organizationChoiceNames(kind, part), kind)
      for (const item of requests) item.resolve(found.find(choice => choice.id === item.id) ?? null)
    } catch (cause) { for (const item of requests) item.reject(cause) }
  }
}
