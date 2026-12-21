import { apiGet, apiPost } from './client'
import type { PageResult } from './paging'

export type NumericInput = number | string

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
}

export interface InitiateDischargeRequest {
  plannedDischargeDate?: string | null
  reason?: string | null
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
