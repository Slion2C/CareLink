import { apiGet, apiPost } from './client'

export interface OutpatientCheckInView {
  registrationId: string
  patientId: string
  doctorId: string
  departmentId: string
  visitDate: string
  queueNo: number | null
  status: string
  checkedInAt: string | null
}

export interface OutpatientCallView {
  registrationId: string
  patientId: string
  doctorId: string
  departmentId?: string | null
  visitDate: string
  queueNo: number | null
  status: string
  calledAt: string | null
  calledBy: string | null
  callCount: number
  skipReason: string | null
}

export interface OutpatientCallQueueView {
  doctorId: string
  visitDate: string
  currentCall: OutpatientCallView | null
  waiting: OutpatientCallView[]
}

export function checkInOutpatientVisit(
  registrationId: string,
  idempotencyKey?: string,
): Promise<OutpatientCheckInView> {
  return apiPost<OutpatientCheckInView>(`/outpatient-visits/${registrationId}/check-in`, {}, idempotencyKey)
}

export function getOutpatientCallQueue(visitDate?: string | null): Promise<OutpatientCallQueueView> {
  return apiGet<OutpatientCallQueueView>('/outpatient-visits/call-queue', {
    params: visitDate ? { visitDate } : {},
  })
}

export function callNextOutpatient(
  visitDate?: string | null,
  idempotencyKey?: string,
): Promise<OutpatientCallView | null> {
  return apiPost<OutpatientCallView | null>(
    '/outpatient-visits/call-next',
    visitDate ? { visitDate } : {},
    idempotencyKey,
  )
}

export function callOutpatientPatient(
  registrationId: string,
  idempotencyKey?: string,
): Promise<OutpatientCallView> {
  return apiPost<OutpatientCallView>(`/outpatient-visits/${registrationId}/call`, {}, idempotencyKey)
}

export function skipOutpatientPatient(
  registrationId: string,
  reason?: string | null,
  idempotencyKey?: string,
): Promise<OutpatientCallView> {
  return apiPost<OutpatientCallView>(
    `/outpatient-visits/${registrationId}/skip`,
    reason ? { reason } : {},
    idempotencyKey,
  )
}

export interface RegistrationSummary {
  registrationId: string
  patientId: string
  doctorId: string
  departmentId: string
  visitDate: string
  status: string
}

export function findTodayRegistrationByPatient(patientId: string): Promise<RegistrationSummary | null> {
  return apiGet<RegistrationSummary | null>('/outpatient-visits/by-patient', { params: { patientId } })
}

export function completeOutpatientVisit(
  registrationId: string,
  idempotencyKey?: string,
): Promise<OutpatientCallView> {
  return apiPost<OutpatientCallView>(`/outpatient-visits/${registrationId}/complete`, {}, idempotencyKey)
}
