import type { ProcurementReceipt, ProcurementVersions } from './procurementPayment'
import { amountMinor } from './expenses.js'

export interface ProcurementVoucherLine { lineNo: number; role: string; side: 'DEBIT' | 'CREDIT'; amount: string; currency: string; supplierReference: string; payableReference: string; sourceReference?: string | null }
export interface ProcurementVoucherDraft {
  procurementPaymentId: string; applicationId: string; businessNo: string; roundNo: number; legalEntityId: string; accountingDate: string; amount: string; currency: string
  supplierReference: string; supplierName: string; payableReference: string; accrualVoucherReference?: string | null; lines: ProcurementVoucherLine[]; basisDigest: string
}
export interface ProcurementRevokeInput extends ProcurementVersions { comment: string }
export const voucherRoles: Record<string, string> = { SUPPLIER_PAYABLE: '供应商应付', BANK_CLEARING: '银行待清算' }
const text = (value: unknown): value is string => typeof value === 'string' && !!value.trim()

/** 凭证必须属于当前单据和轮次，且借贷合计都等于批准金额；不符时不展示。 */
export function validateVoucherDraft(value: ProcurementVoucherDraft, expected: { id: string; applicationId: string; roundNo: number }): ProcurementVoucherDraft {
  if (!value || value.procurementPaymentId !== expected.id || value.applicationId !== expected.applicationId || value.roundNo !== expected.roundNo) throw new Error('凭证草稿不属于当前轮次，请刷新后重试。')
  const total = (side: string) => value.lines.filter(line => line.side === side).reduce((sum, line) => sum + amountMinor(line.amount), 0n)
  const complete = [value.businessNo, value.accountingDate, value.amount, value.currency, value.supplierName, value.payableReference, value.basisDigest].every(text)
    && Array.isArray(value.lines) && value.lines.length > 0 && value.lines.every(line => line && ['DEBIT', 'CREDIT'].includes(line.side) && text(line.role) && text(line.amount) && line.currency === value.currency)
  if (!complete || total('DEBIT') !== amountMinor(value.amount) || total('CREDIT') !== amountMinor(value.amount)) throw new Error('凭证草稿内容不完整或借贷不平，请联系财务核对。')
  return value
}
/** 撤销只接受原单据、原修订且状态确已改变的回执，否则保留原请求供恢复。 */
export function validateRevocationReceipt(value: unknown, id: string, input: ProcurementRevokeInput): ProcurementReceipt {
  const receipt = value as ProcurementReceipt | null
  if (!receipt || receipt.id !== id || !text(receipt.applicationId) || receipt.status !== 'REVOKED' || receipt.requestVersion !== input.requestVersion
    || receipt.applicationVersion !== input.applicationVersion + 1 || !Number.isSafeInteger(receipt.roundNo) || receipt.roundNo < 1) throw new Error('Invalid procurement revocation receipt')
  return receipt
}
export function procurementFinanceError(cause: unknown): string {
  const failure = cause as { status?: number; code?: string; message?: string } | null
  const messages: Record<string, string> = {
    ARCHIVE_NOT_READY: '本轮采购付款不是已批准状态，不能生成凭证草稿或归档。',
    SUPPLIER_PAYMENT_ALREADY_AUTHORIZED: '付款授权已经开始，不能撤销。请在供应商付款进度中办理原授权。',
    CONCURRENCY_CONFLICT: '申请已被其他操作更新，已重新读取，请核对后再决定是否撤销。',
    FORBIDDEN: '当前账号没有办理权限。', NOT_FOUND: '当前账号无法读取这笔采购付款。', RESPONSE_UNREADABLE: '响应未完整接收，请重试。'
  }
  return failure?.code && messages[failure.code] || (failure?.status === 403 || failure?.status === 404 ? '当前账号没有读取或办理权限。' : failure?.message || '操作未完成，请重试。')
}
