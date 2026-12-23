import type { WorkspacePage } from './workspaceNavigation'

/** 与服务端账号视图一致，不含口令和多因素密钥。@author owlzhangfq@gmail.com */
export interface LocalAccount { id: string; tenantId: string; username: string; displayName: string; roles: string[]; enabled: boolean; mfaEnabled: boolean; version: number; createdAt: string; updatedAt: string }
/** local 为 false 表示当前不是用本地账号登录。@author owlzhangfq@gmail.com */
export interface OwnAccount { local: boolean; account: LocalAccount | null }
/** 密钥只在绑定时返回一次，不写入存储。@author owlzhangfq@gmail.com */
export interface MfaEnrollment { secret: string; otpauthUri: string; accountVersion: number }
/** 已保存的身份源，不等于当前登录方式。@author owlzhangfq@gmail.com */
export interface OidcProvider { id: string; providerKey: string; displayName: string; issuerUri: string; clientId: string; clientSecretConfigured: boolean; scopes: string; enabled: boolean; version: number; updatedBy: string; updatedAt: string }
export type OidcProviderInput = { providerKey: string; displayName: string; issuerUri: string; clientId: string; clientSecret?: string; scopes: string; enabled: boolean; expectedVersion?: number }
/** @author owlzhangfq@gmail.com */
export interface RetentionRun { runId: string; cutoffAt: string; archivedCount: number; triggeredBy: string; executedAt: string }
export interface RetentionStatus { scheduledEnabled: boolean; defaultRetentionDays: number; archivedTotal: number; recentRuns: RetentionRun[] }
export interface RetentionPreview { retentionDays: number; cutoffAt: string; eligibleCount: number; more: boolean }

export const accessStates = { NOT_CONFIGURED: '未配置', SAVED: '已保存，未在运行', RUNNING: '当前运行中，未联调', VERIFIED: '联调已验证', FAILED: '验证失败' } as const
export type AccessState = keyof typeof accessStates
export type AccessSection = 'accounts' | 'oidc' | 'retention'
/** 修正入口可能是本页分区、其他页面或部署配置，部署配置不能在页面上修改。@author owlzhangfq@gmail.com */
export const accessCapabilities: Record<string, { label: string; evidence: string; guide: string; section?: AccessSection; page?: WorkspacePage; action?: string }> = {
  LOCAL_LOGIN: { label: '本地账号登录', evidence: '最近一次本地账号登录', guide: '创建成员账号后，登录页会出现本地账号入口。', section: 'accounts', action: '维护成员账号' },
  SECOND_FACTOR: { label: '多因素认证', evidence: '', guide: '由本人在“账号安全”中绑定，管理员不能代为绑定。', page: 'account', action: '打开账号安全' },
  ENTERPRISE_LOGIN: { label: '企业登录', evidence: '当前管理员的企业登录', guide: '企业登录由部署配置启用，修改后需要重启服务，见 docs/enterprise-oidc.md。', section: 'oidc', action: '查看身份源' },
  AUDIT_RETENTION: { label: '审计归档', evidence: '最近一次手动归档', guide: '定时归档由部署配置 agentflow.audit.retention-enabled 启用。', section: 'retention', action: '查看归档' },
  MODEL: { label: '模型服务', evidence: '最近一次模型调用', guide: '模型地址和密钥由部署配置提供，见 docs/draft-assist.md。', page: 'operations', action: '查看运行结果' },
  EMAIL: { label: '邮件通知', evidence: '最近一次投递', guide: '渠道和收件绑定由部署配置或通知绑定接口提供，见 docs/notification-delivery.md。', page: 'notifications', action: '查看投递' },
  ENTERPRISE_IM: { label: '企业微信通知', evidence: '最近一次投递', guide: '渠道和收件绑定由部署配置或通知绑定接口提供，见 docs/wecom-notifications.md。', page: 'notifications', action: '查看投递' }
}
/** @author owlzhangfq@gmail.com */
export interface AccessItem { capability: string; state: AccessState; lastSucceededAt: string | null; lastFailedAt: string | null; message: string; targets: { purpose: string; providerId: string; model: string; host: string }[] }
export interface AccessStatus { checkedAt: string; activeIssuer: string | null; activeClientId: string | null; savedProviders: number; items: AccessItem[] }

export const accountRoles: Record<string, string> = { EMPLOYEE: '员工', APPROVER: '审批人', MANAGER: '部门主管', FINANCE: '财务', CASHIER: '出纳', FINANCE_CONFIG_ADMIN: '财务配置管理员', PROCESS_ADMIN: '流程管理员', ADMIN: '平台管理员' }
export const MIN_PASSWORD_LENGTH = 10
export const RETENTION_DAYS = { min: 30, max: 3650 }
/** 绑定页面最多保留密钥的时间，超时后需重新开始。 */
export const MFA_SECRET_VISIBLE_MS = 5 * 60 * 1000

const object = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value)
const has = (values: object, key: unknown) => typeof key === 'string' && Object.prototype.hasOwnProperty.call(values, key)
const text = (row: Record<string, unknown>, ...keys: string[]) => keys.every(key => typeof row[key] === 'string')
const flag = (row: Record<string, unknown>, ...keys: string[]) => keys.every(key => typeof row[key] === 'boolean')
const count = (value: unknown) => typeof value === 'number' && Number.isSafeInteger(value) && value >= 0
const time = (value: unknown) => typeof value === 'string' && Number.isFinite(Date.parse(value))
const invalid = () => new Error('服务返回的内容不完整，请重新读取。')

function account(value: unknown): value is LocalAccount {
  return object(value) && text(value, 'id', 'tenantId', 'username', 'displayName') && flag(value, 'enabled', 'mfaEnabled') && count(value.version)
    && Array.isArray(value.roles) && value.roles.every(role => typeof role === 'string') && time(value.createdAt) && time(value.updatedAt)
}
export function readAccounts(value: unknown): LocalAccount[] {
  if (!Array.isArray(value) || !value.every(account)) throw invalid()
  return value
}
export function readOwnAccount(value: unknown): OwnAccount {
  if (!object(value) || typeof value.local !== 'boolean' || (value.local ? !account(value.account) : value.account != null)) throw invalid()
  return { local: value.local, account: value.local ? value.account as LocalAccount : null }
}
export function readEnrollment(value: unknown): MfaEnrollment {
  if (!object(value) || typeof value.secret !== 'string' || !/^[A-Z2-7]{16,}$/.test(value.secret) || typeof value.otpauthUri !== 'string' || !value.otpauthUri.startsWith('otpauth://totp/')) throw invalid()
  return value as unknown as MfaEnrollment
}
/** 返回内容里出现密钥原文时整份拒绝，不在页面展示。 */
export function readProviders(value: unknown): OidcProvider[] {
  if (!Array.isArray(value) || !value.every(row => object(row) && !('clientSecret' in row) && text(row, 'id', 'providerKey', 'displayName', 'issuerUri', 'clientId', 'scopes', 'updatedBy') && flag(row, 'clientSecretConfigured', 'enabled') && count(row.version) && time(row.updatedAt))) throw invalid()
  return value as OidcProvider[]
}
const run = (row: unknown) => object(row) && text(row, 'runId', 'triggeredBy') && count(row.archivedCount) && time(row.cutoffAt) && time(row.executedAt)
export function readRetention(value: unknown): RetentionStatus {
  if (!object(value) || !flag(value, 'scheduledEnabled') || !count(value.defaultRetentionDays) || !count(value.archivedTotal) || !Array.isArray(value.recentRuns) || !value.recentRuns.every(run)) throw invalid()
  return value as unknown as RetentionStatus
}
export function readRetentionPreview(value: unknown): RetentionPreview {
  if (!object(value) || !count(value.retentionDays) || !count(value.eligibleCount) || typeof value.more !== 'boolean' || !time(value.cutoffAt)) throw invalid()
  return value as unknown as RetentionPreview
}
/** “联调已验证”和“验证失败”必须带有对应的时间，否则不采信。 */
export function readAccessStatus(value: unknown): AccessStatus {
  const optional = (entry: unknown) => entry === null || time(entry)
  if (!object(value) || !time(value.checkedAt) || !count(value.savedProviders) || ![value.activeIssuer, value.activeClientId].every(entry => entry === null || typeof entry === 'string')
    || !Array.isArray(value.items) || !value.items.every(row => object(row) && has(accessCapabilities, row.capability) && has(accessStates, row.state) && typeof row.message === 'string'
      && optional(row.lastSucceededAt) && optional(row.lastFailedAt) && (row.state !== 'VERIFIED' || row.lastSucceededAt !== null)
      && Array.isArray(row.targets) && row.targets.every(target => object(target) && text(target, 'purpose', 'providerId', 'model', 'host')))
    || new Set(value.items.map(row => row.capability)).size !== value.items.length) throw invalid()
  return value as unknown as AccessStatus
}

export const localTime = (value: string) => new Date(value).toLocaleString('zh-CN', { hour12: false })
/** 动态码为 6 位数字，允许带空格输入。 */
export const totpDigits = (value: string) => value.replace(/\s/g, '')
export const validTotp = (value: string) => /^\d{6}$/.test(totpDigits(value))
export function newPasswordError(password: string, repeated: string): string {
  if (password.trim().length < MIN_PASSWORD_LENGTH) return `新口令至少 ${MIN_PASSWORD_LENGTH} 个字符。`
  if (!/\p{L}/u.test(password) || !/\d/.test(password)) return '新口令需要同时包含字母和数字。'
  return password === repeated ? '' : '两次输入的新口令不一致。'
}
/** 已保存的身份源与部署实际使用的是否一致；一致也只说明参数相同。 */
export function providerEffect(row: OidcProvider, status: AccessStatus | null): string {
  if (!status) return '当前登录方式尚未读取。'
  if (!status.activeIssuer) return '已保存，当前没有启用企业登录。'
  const trim = (value: string) => value.replace(/\/$/, '')
  return trim(row.issuerUri) === trim(status.activeIssuer) && row.clientId === status.activeClientId ? '与当前部署使用的身份源参数一致。' : '已保存，当前登录没有使用。'
}
