import { parseConditionExpression, type ConditionExpression } from './conditionSyntax.js'
import { validConditionRow, type ConditionRow } from './conditionBuilder.js'
import { baseValueError, compareDecimal, emptyValue, isDetailRow, ownValue, validDecimal, type FormField } from './formSchema.js'

/** 数字字段的固定计算方式；浏览器只用于即时显示，保存结果以服务端为准。@author owlzhangfq@gmail.com */
export interface FieldCalculation { operation: 'SUM' | 'SUBTRACT' | 'MULTIPLY' | 'DAYS'; operands: string[]; scale?: number | null }
export const calculationOperations = [
  { value: 'SUM', label: '合计' }, { value: 'SUBTRACT', label: '依次相减' }, { value: 'MULTIPLY', label: '相乘' }, { value: 'DAYS', label: '起止日期天数（含首尾）' }
] as const
export const presenceOnlyTypes = ['TABLE', 'ATTACHMENT', 'MULTI_SELECT', 'PERSON', 'DEPARTMENT']
const ownRestricted = (field: FormField) => !!field.sensitive || Object.values(field.nodeAccess ?? {}).some(access => access === 'MASKED' || access === 'HIDDEN')
const restricted = (field: FormField) => ownRestricted(field) || !!field.columns?.some(ownRestricted)

const ownRules = (field: FormField) => field.visibleWhen != null || field.calculation != null
const ownVersionThree = (field: FormField) => ownRules(field) || ['MULTI_SELECT', 'PERSON', 'DEPARTMENT'].includes(field.type)
/** 明细只有一层；导入的错误结构可能嵌套，不能递归读取。 */
export const hasRules = (fields: FormField[]): boolean => fields.some(field => ownRules(field) || !!field.columns?.some(ownRules))
/** 多选、组织字段和两类规则需要格式版本 3，旧程序不会误读。 */
export const requiresRulesVersion = (fields: FormField[]): boolean => fields.some(field => ownVersionThree(field) || !!field.columns?.some(ownVersionThree))

/** 可用于计算的来源；合计可以引用前面明细中的数字列。 */
export function calculationSources(earlier: FormField[], operation: string): { value: string; label: string }[] {
  const type = operation === 'DAYS' ? 'DATE' : 'NUMBER'
  return earlier.flatMap(field => field.type === type ? [{ value: field.key, label: field.label }]
    : operation === 'SUM' && field.type === 'TABLE' ? (field.columns ?? []).filter(column => column.type === 'NUMBER').map(column => ({ value: `${field.key}.${column.key}`, label: `${field.label} / ${column.label}` })) : [])
}
/** 规则只能引用排在前面的字段；返回面向设计者的提示。 */
export function ruleErrors(field: FormField, earlier: FormField[], column: boolean): Record<string, string> {
  const errors: Record<string, string> = {}
  if (field.visibleWhen != null) {
    if (column) errors.visibleWhen = '明细列不支持显示条件。'
    else if (!validCondition(field.visibleWhen, earlier)) errors.visibleWhen = '显示条件只能使用排在前面的字段，且判断方式和取值须有效。'
  }
  const calculation = field.calculation
  if (calculation != null) {
    const sources = calculationSources(earlier, calculation.operation), operands = calculation.operands
    const minimum = calculation.operation === 'SUM' ? 1 : 2, maximum = calculation.operation === 'DAYS' ? 2 : 20
    if (field.type !== 'NUMBER') errors.calculation = '只有数字字段可以自动计算。'
    else if (!calculationOperations.some(item => item.value === calculation.operation) || !Array.isArray(operands)) errors.calculation = '请选择支持的计算方式。'
    else if (operands.length < minimum || operands.length > maximum) errors.calculation = calculation.operation === 'DAYS' ? '请依次选择开始日期和结束日期。' : `请选择 ${minimum} 至 ${maximum} 个来源。`
    else if (new Set(operands).size !== operands.length || operands.some(operand => !sources.some(source => source.value === operand))) errors.calculation = '计算来源须是排在前面的同类字段，且不能重复。'
    else if (calculation.scale != null && (!Number.isInteger(calculation.scale) || calculation.scale < 0 || calculation.scale > 18)) errors.calculation = '小数位数须为 0 至 18 之间的整数。'
    else if (!field.sensitive && operands.some(operand => earlier.some(source => source.key === operand.split('.')[0] && restricted(source)))) errors.calculation = '来源包含敏感或受限字段，请把计算结果也标为敏感字段。'
  }
  return errors
}
function validCondition(source: string, fields: FormField[]): boolean {
  const ast = parseConditionExpression(source)
  const check = (node: ConditionExpression): boolean => node.kind === 'comparison' ? validConditionRow(node.row, fields, 2)
    : node.kind === 'group' || node.kind === 'not' ? check(node.term) : node.terms.every(check)
  return !!ast && check(ast)
}

/** 按字段顺序处理一遍：清除不适用的内容并重算结果，未填对的值按未填写处理。 */
export function applyFormRules(fields: FormField[], payload: Record<string, unknown>): { values: Record<string, unknown>; inapplicable: Set<string> } {
  const inapplicable = new Set<string>()
  if (!hasRules(fields)) return { values: payload, inapplicable }
  const values = { ...payload }, valid = new Map<string, unknown>()
  for (const field of fields) {
    if (field.visibleWhen != null) {
      const ast = parseConditionExpression(field.visibleWhen)
      // 设计中的条件尚未写完时保持显示，避免预览中的字段突然消失。
      if (ast && !matches(ast, fields, valid)) { inapplicable.add(field.key); delete values[field.key]; continue }
    }
    const rows = ownValue(values, field.key)
    if (field.type === 'TABLE' && hasRules(field.columns ?? []) && Array.isArray(rows)) values[field.key] = rows.map(row => {
      if (!isDetailRow(row)) return row
      const cells = { ...row }, known = new Map<string, unknown>()
      for (const column of field.columns ?? []) settle(column, cells, known)
      return cells
    })
    settle(field, values, valid)
  }
  return { values, inapplicable }
}
function settle(field: FormField, values: Record<string, unknown>, valid: Map<string, unknown>) {
  if (field.calculation) {
    const result = calculate(field.calculation, valid)
    if (result === null) delete values[field.key]; else values[field.key] = result
  }
  const value = ownValue(values, field.key)
  if (!emptyValue(value, field.type) && (field.type === 'TABLE' || !baseValueError(field, value, false))) valid.set(field.key, value)
}
function matches(node: ConditionExpression, fields: FormField[], values: Map<string, unknown>): boolean {
  if (node.kind === 'comparison') return compare(node.row, fields, values)
  if (node.kind === 'group') return matches(node.term, fields, values)
  if (node.kind === 'not') return !matches(node.term, fields, values)
  return node.kind === 'AND' ? node.terms.every(term => matches(term, fields, values)) : node.terms.some(term => matches(term, fields, values))
}
function compare(row: ConditionRow, fields: FormField[], values: Map<string, unknown>): boolean {
  const value = values.get(row.field)
  if (value === undefined) return row.operator === 'NOT_EXISTS'
  if (row.operator === 'EXISTS') return true
  if (row.operator === 'NOT_EXISTS') return false
  if (row.operator === 'IN') return Array.isArray(value) ? value.some(item => row.values?.includes(item as string)) : !!row.values?.includes(value as string)
  const text = String(value)
  const order = fields.find(field => field.key === row.field)?.type === 'NUMBER'
    ? validDecimal(row.value) ? compareDecimal(text, row.value) : NaN : text === row.value ? 0 : text < row.value ? -1 : 1
  switch (row.operator) {
    case '==': return order === 0
    case '!=': return order !== 0
    case '>': return order > 0
    case '>=': return order >= 0
    case '<': return order < 0
    case '<=': return order <= 0
    default: return false
  }
}

/** 整数加小数位表示，避免金额经过浮点数。@author owlzhangfq@gmail.com */
interface Decimal { units: bigint; scale: number }
const decimal = (text: string): Decimal => ({ units: BigInt(text.replace('.', '')), scale: text.split('.')[1]?.length ?? 0 })
const align = (value: Decimal, scale: number) => value.units * 10n ** BigInt(scale - value.scale)
function combine(left: Decimal, right: Decimal, sign: bigint): Decimal {
  const scale = Math.max(left.scale, right.scale)
  return { units: align(left, scale) + sign * align(right, scale), scale }
}
/** 合计忽略未填写项；其余计算缺任一项时没有结果。 */
export function calculate(calculation: FieldCalculation, values: Map<string, unknown>): string | null {
  const { operation, operands } = calculation
  if (operation === 'SUM') {
    const numbers = operands.flatMap(operand => {
      const [key, column] = operand.split('.')
      const value = values.get(key!)
      return column === undefined ? [value] : Array.isArray(value) ? value.map(row => isDetailRow(row) ? ownValue(row, column) : undefined) : []
    }).filter(validDecimal).map(decimal)
    return numbers.length ? text(numbers.reduce((sum, value) => combine(sum, value, 1n), { units: 0n, scale: 0 }), calculation.scale) : null
  }
  const found = operands.map(operand => values.get(operand))
  if (!found.length || found.some(value => typeof value !== 'string')) return null
  if (operation === 'DAYS') {
    const [start, end] = found.map(value => Date.parse(value + 'T00:00:00Z'))
    return text({ units: BigInt(Math.round((end! - start!) / 86400000) + 1), scale: 0 }, calculation.scale)
  }
  const numbers = (found as string[]).map(decimal)
  return text(numbers.reduce((left, right) => operation === 'MULTIPLY' ? { units: left.units * right.units, scale: left.scale + right.scale } : combine(left, right, -1n)), calculation.scale)
}
/** 指定小数位时四舍五入，与服务端的 HALF_UP 一致。 */
function text(value: Decimal, scale?: number | null): string {
  let { units } = value, places = value.scale
  if (scale != null && scale >= places) { units = align(value, scale); places = scale }
  else if (scale != null) {
    const divisor = 10n ** BigInt(places - scale), size = units < 0n ? -units : units
    const rounded = (size + divisor / 2n) / divisor
    units = units < 0n ? -rounded : rounded; places = scale
  }
  const digits = (units < 0n ? -units : units).toString().padStart(places + 1, '0')
  return (units < 0n ? '-' : '') + (places ? digits.slice(0, -places) + '.' + digits.slice(-places) : digits)
}
