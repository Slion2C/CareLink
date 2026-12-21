import { apiGet, apiPut } from './client'

export interface ConsultationForm {
  chiefComplaint: string
  presentIllness: string
  pastHistory: string
  physicalExam: string
  initialDiagnosis: string
  note: string
}

export interface ConsultationSaveRequest extends ConsultationForm {
  version?: number | null
}

export interface ConsultationView extends ConsultationForm {
  consultationId: string
  consultationNo: string
  emrCategory: 'INPATIENT' | 'OUTPATIENT' | string
  encounterId: string | null
  registrationId: string | null
  patientId: string
  doctorId: string
  departmentId: string
  status: string
  emrRecordId: string | null
  aiGenerationId: string | null
  version: number
  createdAt: string
  updatedAt: string
}

export function fetchOutpatientConsultation(registrationId: string): Promise<ConsultationView | null> {
  return apiGet<ConsultationView | null>(`/outpatient-visits/${registrationId}/consultation`)
}

export function saveOutpatientConsultation(
  registrationId: string,
  body: ConsultationSaveRequest,
  idempotencyKey: string,
): Promise<ConsultationView> {
  return apiPut<ConsultationView>(`/outpatient-visits/${registrationId}/consultation`, body, idempotencyKey)
}

export function fetchInpatientConsultation(encounterId: string): Promise<ConsultationView | null> {
  return apiGet<ConsultationView | null>(`/encounters/${encounterId}/consultation`)
}

export function saveInpatientConsultation(
  encounterId: string,
  body: ConsultationSaveRequest,
  idempotencyKey: string,
): Promise<ConsultationView> {
  return apiPut<ConsultationView>(`/encounters/${encounterId}/consultation`, body, idempotencyKey)
}
