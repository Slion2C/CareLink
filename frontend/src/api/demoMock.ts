import { apiGet, apiPost, ApiError } from './client'
import { issueDemoToken } from './demoAuth'
import { InpatientErrorCode } from '../types/api'
import type { OutpatientCallView } from './outpatientCall'

/**
 * 演示沙箱 mock 端点鉴权口径（后端 SecurityConfig）：ADMIN 角色或内部密钥头，
 * 医生等业务角色直接调用返回 403。本地演示时先以演示登录取 ADMIN token
 * （仅 demo-auth 开启的本地环境可签发）再调用，不切换当前会话身份；
 * 完成接诊的医生归属由请求体 doctorId 校验（后端 ADMIN 代办口径）。
 */
let adminTokenCache: { token: string; expiresAt: number } | null = null
let adminTokenPromise: Promise<string> | null = null

export function resetDemoMockAdminTokenForTests(): void {
  adminTokenCache = null
  adminTokenPromise = null
}

async function fetchAdminToken(): Promise<string> {
  const issued = await issueDemoToken('ADMIN')
  const ttlMs = Math.max((issued.expiresInSeconds ?? 0) - 60, 0) * 1000
  adminTokenCache = { token: issued.token, expiresAt: Date.now() + ttlMs }
  return issued.token
}

async function adminAuthHeaders(forceRefresh = false): Promise<Record<string, string>> {
  if (!forceRefresh && adminTokenCache && adminTokenCache.expiresAt > Date.now()) {
    return { Authorization: `Bearer ${adminTokenCache.token}` }
  }
  if (!adminTokenPromise) {
    adminTokenPromise = fetchAdminToken().finally(() => {
      adminTokenPromise = null
    })
  }
  const token = await adminTokenPromise
  return token ? { Authorization: `Bearer ${token}` } : {}
}

async function withAdminAuth<T>(
  call: (headers: Record<string, string>) => Promise<T>,
): Promise<T> {
  try {
    return await call(await adminAuthHeaders())
  } catch (error) {
    // ADMIN token 失效（401）时清缓存重取一次；其余错误原样抛出。
    if (error instanceof ApiError && error.code === InpatientErrorCode.UNAUTHORIZED) {
      adminTokenCache = null
      return call(await adminAuthHeaders(true))
    }
    throw error
  }
}

export interface MockQueueEntry {
  registrationId: string
  patientId: string
  doctorId?: string | null
  departmentId?: string | null
  visitDate?: string | null
  queueNo?: number | null
  status?: string | null
  allergyStatus?: string | null
  allergyLabel?: string | null
}

export interface MockPatientHint {
  patientId: string
  allergyStatus: string
  label: string
}

export interface MockQuickExam {
  id: string
  name: string
  examType?: string | null
}

export interface MockQuickDrug {
  id: string
  name: string
}

export interface MockScenarios {
  outpatientQueue: MockQueueEntry[]
  patientHints: MockPatientHint[]
  quickExams: MockQuickExam[]
  quickDrugs: MockQuickDrug[]
}

export interface MockArrivalRequest {
  doctorId?: string
  departmentId?: string
  patientId?: string
  visitDate?: string
  autoCheckIn?: boolean
}

export interface MockArrivalView {
  registrationId: string
  patientId?: string
  doctorId?: string
  departmentId?: string
  visitDate?: string
  queueNo?: number | null
  status: string
  checkedInAt?: string | null
}

export interface MockCompleteVisitRequest {
  doctorId?: string
}

export interface MockPayOrderStatus {
  payOrderNo: string
  bizType?: string
  bizOrderNo?: string
  patientId?: string
  amount?: number
  paidAmount?: number
  refundedAmount?: number
  status: string
  [key: string]: unknown
}

export interface MockExamCompleteRequest {
  examResult?: string
  resultFileId?: string
  equipmentId?: string
  assignReason?: string
  finishTime?: string
  executorDoctorId?: string
}

export interface MockExamRequestView {
  examRequestId: string
  examState: string
  checkInStatus?: string
  examResult?: string | null
  resultFileId?: string | null
  [key: string]: unknown
}

export interface MockPharmacyEventRequest {
  pharmacyStatus: string
  returnReason?: string | null
  shortages?: unknown
  payStatus?: string | null
  payOrderNo?: string | null
  reviewResult?: string | null
  reviewRemark?: string | null
}

export interface MockPrescriptionView {
  prescriptionId: string
  prescriptionNo: string
  pharmacyStatus: string
  payStatus?: string | null
  payOrderNo?: string | null
  returnReason?: string | null
  shortages?: unknown
  [key: string]: unknown
}

export function fetchMockScenarios(): Promise<MockScenarios> {
  return withAdminAuth((headers) => apiGet<MockScenarios>('/demo-auth/mock/scenarios', { headers }))
}

export function simulateMockPatientArrival(body: MockArrivalRequest = {}): Promise<MockArrivalView> {
  return withAdminAuth((headers) =>
    apiPost<MockArrivalView>('/demo-auth/mock/outpatient-visits/simulate-arrival', body, null, { headers }))
}

export function completeMockOutpatientVisit(
  registrationId: string,
  body: MockCompleteVisitRequest = {},
): Promise<OutpatientCallView> {
  return withAdminAuth((headers) => apiPost<OutpatientCallView>(
    `/demo-auth/mock/outpatient-visits/${encodeURIComponent(registrationId.trim())}/complete`,
    body,
    null,
    { headers },
  ))
}

export function markMockPayOrderPaid(payOrderNo: string): Promise<MockPayOrderStatus> {
  return withAdminAuth((headers) => apiPost<MockPayOrderStatus>(
    `/demo-auth/mock/pay-orders/${encodeURIComponent(payOrderNo.trim())}/pay`,
    {},
    null,
    { headers },
  ))
}

export function completeMockExamRequest(
  examRequestId: string,
  body: MockExamCompleteRequest = {},
): Promise<MockExamRequestView> {
  return withAdminAuth((headers) => apiPost<MockExamRequestView>(
    `/demo-auth/mock/exam-requests/${encodeURIComponent(examRequestId.trim())}/complete`,
    body,
    null,
    { headers },
  ))
}

export function triggerMockPharmacyEvent(
  prescriptionNo: string,
  body: MockPharmacyEventRequest,
): Promise<MockPrescriptionView> {
  return withAdminAuth((headers) => apiPost<MockPrescriptionView>(
    `/demo-auth/mock/prescriptions/${encodeURIComponent(prescriptionNo.trim())}/pharmacy-event`,
    body,
    null,
    { headers },
  ))
}

export function resetMockDemoData(): Promise<MockScenarios> {
  return withAdminAuth((headers) =>
    apiPost<MockScenarios>('/demo-auth/mock/reset', {}, null, { headers }))
}
