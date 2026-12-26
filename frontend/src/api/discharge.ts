import { apiGet, apiPost } from './client'
import type { PageResult } from './paging'

export type NumericInput = number | string

/** 医保类型（issue #22 费用/医保结算）；null/缺失表示未知，按待确认处理，不要默认成自费。 */
export type InsuranceType =
  | 'EMPLOYEE_MI' // 职工医保
  | 'RESIDENT_MI' // 居民医保
  | 'SELF_PAY' // 自费
  | 'COMMERCIAL' // 商业保险
  | 'CROSS_PROVINCE' // 异地医保

/** 费用医保拆分状态：CONFIRMED 已拆分 / PENDING_INSURANCE 待确认。 */
export type ChargeSplitStatus = 'CONFIRMED' | 'PENDING_INSURANCE'

export interface DischargeProcess {
  dischargeId: string
  dischargeNo: string
  encounterId: string
  status: string
  plannedDischargeDate: string | null
  initiatedBy: string
  initiatedAt: string | null
  dischargeSummaryRecordId: string | null
  settlementNo: string | null
  payOrderNo: string | null
  payerUserId: string | null
  settlementAmount: number | null
  settlementStatus: string
  completedAt: string | null
  cancelReason: string | null
  dischargeType: string | null
  debtWarning: boolean
  drgHint: string | null
  followUpOwner: string | null
  followUpPhone: string | null
  consentDocRef: string | null
  version: number
}

export interface ChargeItem {
  chargeId: string
  encounterId: string
  chargeKey: string
  sourceType: string
  sourceId: string | null
  itemCode: string
  itemName: string
  quantity: number
  unit: string
  unitPrice: number
  amount: number
  chargeDate: string
  status: string
  settlementNo: string | null
  payOrderNo: string | null
  voidReason: string | null
  selfPayFlag: boolean
  reimbursableFlag: boolean
  version: number
  // issue #22 费用分类与医保拆分（只增不删；旧接口/演示数据可能缺失，全部可选）
  category?: string | null
  categoryLabel?: string | null
  /** 自付金额；拆分待确认时为 null，UI 显示「待确认」不得显示 0。 */
  selfPayAmount?: number | null
  /** 医保报销金额；拆分待确认时为 null，UI 显示「待确认」不得显示 0。 */
  reimbursableAmount?: number | null
  insuranceType?: InsuranceType | (string & {}) | null
  splitStatus?: ChargeSplitStatus | (string & {}) | null
  splitRuleSource?: string | null
}

export interface ChargeGenerateResult {
  encounterId: string
  generatedCount: number
  totalAmount: number
  items: ChargeItem[]
  generatedAt: string
}

export interface ChargeSubmitResult {
  encounterId: string
  batchNo: string
  submittedCount: number
  totalAmount: number
  status: string
  submittedAt: string
  payOrderNo: string | null
  bizOrderNo: string
}

export interface AccountChargeCategory {
  category: string
  categoryLabel?: string | null
  amount: number
  /** 该分类已拆分的自付合计；无已拆分项时可为 null（待确认）。 */
  selfPayAmount?: number | null
  /** 该分类已拆分的医保报销合计；无已拆分项时可为 null（待确认）。 */
  reimbursableAmount?: number | null
  count: number
}

export interface AccountDailyCharge {
  chargeDate: string
  amount: number
  selfPayAmount?: number | null
  reimbursableAmount?: number | null
}

export interface AccountSummary {
  encounterId: string
  inpatientNo: string
  occurredAmount: number
  settledAmount: number
  outstandingAmount: number
  settlementStatus: string
  payOrderNo: string | null
  payStatus: string | null
  source: string
  lastSyncedAt: string
  // issue #22 医保拆分汇总（只增不删；旧接口/演示数据可能缺失，全部可选）
  insuranceType?: InsuranceType | (string & {}) | null
  selfPayAmount?: number | null
  reimbursableAmount?: number | null
  /** 拆分待确认的费用总额。 */
  pendingSplitAmount?: number | null
  categories?: AccountChargeCategory[] | null
  daily?: AccountDailyCharge[] | null
}

export type DischargeType = 'IMPROVED' | 'WITH_MEDS' | 'PENDING_LAB' | 'AGAINST_ADVICE' | 'TRANSFER' | 'DEATH'

export interface InitiateDischargeRequest {
  plannedDischargeDate?: string | null
  reason?: string | null
  dischargeType?: DischargeType | null
  followUpOwner?: string | null
  followUpPhone?: string | null
  consentDocRef?: string | null
}

export interface CompleteDischargeRequest {
  settlementNo?: string | null
  note?: string | null
}

export interface CancelDischargeRequest {
  reason: string
  version: number
}

export interface GenerateChargeRequest {
  fromDate: string
  toDate: string
  forceRecalculate?: boolean | null
}

export interface SubmitChargeRequest {
  chargeIds?: string[] | null
  payerUserId: string
}

export interface AdjustChargeRequest {
  quantity: NumericInput
  unitPrice: NumericInput
  amount: NumericInput
  reason: string
  version: number
}

export interface VoidChargeRequest {
  reason: string
  version: number
}

export interface ChargeQuery {
  status?: string
  page?: number
  size?: number
}

export function initiateDischarge(
  encounterId: string,
  body: InitiateDischargeRequest,
  idempotencyKey: string,
): Promise<DischargeProcess> {
  return apiPost<DischargeProcess>(`/encounters/${encounterId}/discharge`, body, idempotencyKey)
}

export function fetchDischarge(dischargeId: string): Promise<DischargeProcess> {
  return apiGet<DischargeProcess>(`/discharges/${dischargeId}`)
}

export function fetchEncounterDischarge(encounterId: string): Promise<DischargeProcess | null> {
  return apiGet<DischargeProcess | null>(`/encounters/${encounterId}/discharge`)
}

export function completeDischarge(
  dischargeId: string,
  body: CompleteDischargeRequest,
  idempotencyKey: string,
): Promise<DischargeProcess> {
  return apiPost<DischargeProcess>(`/discharges/${dischargeId}/complete`, body, idempotencyKey)
}

export function cancelDischarge(
  dischargeId: string,
  body: CancelDischargeRequest,
  idempotencyKey: string,
): Promise<DischargeProcess> {
  return apiPost<DischargeProcess>(`/discharges/${dischargeId}/cancel`, body, idempotencyKey)
}

export function fetchCharges(encounterId: string, query?: ChargeQuery): Promise<PageResult<ChargeItem>> {
  return apiGet<PageResult<ChargeItem>>(`/encounters/${encounterId}/charges`, { params: query })
}

export function generateCharges(
  encounterId: string,
  body: GenerateChargeRequest,
  idempotencyKey: string,
): Promise<ChargeGenerateResult> {
  return apiPost<ChargeGenerateResult>(`/encounters/${encounterId}/charges/generate`, body, idempotencyKey)
}

export function submitCharges(
  encounterId: string,
  body: SubmitChargeRequest,
  idempotencyKey: string,
): Promise<ChargeSubmitResult> {
  return apiPost<ChargeSubmitResult>(`/encounters/${encounterId}/charges/submit`, body, idempotencyKey)
}

export function fetchAccount(encounterId: string): Promise<AccountSummary> {
  return apiGet<AccountSummary>(`/encounters/${encounterId}/account`)
}

export function voidCharge(
  chargeId: string,
  body: VoidChargeRequest,
  idempotencyKey: string,
): Promise<ChargeItem> {
  return apiPost<ChargeItem>(`/charges/${chargeId}/void`, body, idempotencyKey)
}

export function adjustCharge(
  chargeId: string,
  body: AdjustChargeRequest,
  idempotencyKey: string,
): Promise<ChargeItem> {
  return apiPost<ChargeItem>(`/charges/${chargeId}/adjust`, body, idempotencyKey)
}
