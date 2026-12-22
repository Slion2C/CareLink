import { apiGet, apiPost } from './client'
import type { OutpatientCallView } from './outpatientCall'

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
  return apiGet<MockScenarios>('/demo-auth/mock/scenarios')
}

export function simulateMockPatientArrival(body: MockArrivalRequest = {}): Promise<MockArrivalView> {
  return apiPost<MockArrivalView>('/demo-auth/mock/outpatient-visits/simulate-arrival', body)
}

export function completeMockOutpatientVisit(
  registrationId: string,
  body: MockCompleteVisitRequest = {},
): Promise<OutpatientCallView> {
  return apiPost<OutpatientCallView>(
    `/demo-auth/mock/outpatient-visits/${encodeURIComponent(registrationId.trim())}/complete`,
    body,
  )
}

export function markMockPayOrderPaid(payOrderNo: string): Promise<MockPayOrderStatus> {
  return apiPost<MockPayOrderStatus>(
    `/demo-auth/mock/pay-orders/${encodeURIComponent(payOrderNo.trim())}/pay`,
    {},
  )
}

export function completeMockExamRequest(
  examRequestId: string,
  body: MockExamCompleteRequest = {},
): Promise<MockExamRequestView> {
  return apiPost<MockExamRequestView>(
    `/demo-auth/mock/exam-requests/${encodeURIComponent(examRequestId.trim())}/complete`,
    body,
  )
}

export function triggerMockPharmacyEvent(
  prescriptionNo: string,
  body: MockPharmacyEventRequest,
): Promise<MockPrescriptionView> {
  return apiPost<MockPrescriptionView>(
    `/demo-auth/mock/prescriptions/${encodeURIComponent(prescriptionNo.trim())}/pharmacy-event`,
    body,
  )
}

export function resetMockDemoData(): Promise<MockScenarios> {
  return apiPost<MockScenarios>('/demo-auth/mock/reset', {})
}
