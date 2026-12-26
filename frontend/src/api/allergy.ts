import { apiGet, apiPatch, apiPost } from './client'
import type { PageResult } from './paging'

export interface AllergyItemView {
  allergyId: string
  allergyType: string
  allergenName: string
  reaction: string | null
  severity: string
  sourceType: string
  status: string
  recordedBy: string | null
  reviewedBy: string | null
  reviewedAt: string | null
  createdAt: string | null
  updatedAt: string | null
}

export interface AllergyProfileView {
  patientId: string
  allergyStatus: string
  version: number
  reviewedBy: string | null
  reviewedAt: string | null
  updatedAt: string | null
  items: AllergyItemView[]
}

export interface AllergyCreateRequest {
  allergyType: string
  allergenName: string
  reaction?: string | null
  severity?: string | null
  purpose?: string | null
  encounterId?: string | null
  registrationId?: string | null
  applicationId?: string | null
}

export interface AllergyCreateView {
  patientId: string
  allergyId: string
  status: string
  allergyStatus: string
  version: number
}

export interface AllergyReviewRequest {
  version: number
  decision: string
  allergyId?: string | null
  reason?: string | null
  purpose?: string | null
  encounterId?: string | null
  registrationId?: string | null
  applicationId?: string | null
}

export interface AllergyReviewView {
  patientId: string
  allergyStatus: string
  version: number
  allergyId: string | null
  status: string | null
  reviewedAt: string | null
}

export interface AllergyUpdateRequest {
  version: number
  allergyType?: string | null
  allergenName?: string | null
  reaction?: string | null
  severity?: string | null
  purpose?: string | null
  encounterId?: string | null
  registrationId?: string | null
  applicationId?: string | null
}

export interface AllergyEventView {
  eventId: string
  patientId: string
  allergyId: string | null
  profileVersion: number
  action: string
  actorUserId: string | null
  /** 后端按 actorUserId 解析的操作人姓名；解析不到为 null，前端兜底显示。 */
  actorName?: string | null
  reason: string | null
  snapshot: unknown
  createdAt: string | null
}

export interface AllergyQueryParams {
  purpose?: string
  encounterId?: string
  registrationId?: string
  applicationId?: string
}

export interface AllergyHistoryQueryParams extends AllergyQueryParams {
  allergyId?: string
  page?: number
  size?: number
}

export function getAllergyProfile(
  patientId: string,
  params?: AllergyQueryParams,
): Promise<AllergyProfileView> {
  return apiGet<AllergyProfileView>(`/patients/${patientId}/allergies`, {
    params: params ?? {},
  })
}

export function createAllergy(
  patientId: string,
  body: AllergyCreateRequest,
  idempotencyKey?: string,
): Promise<AllergyCreateView> {
  return apiPost<AllergyCreateView>(`/patients/${patientId}/allergies`, body, idempotencyKey)
}

export function reviewAllergy(
  patientId: string,
  body: AllergyReviewRequest,
  idempotencyKey?: string,
): Promise<AllergyReviewView> {
  return apiPatch<AllergyReviewView>(`/patients/${patientId}/allergies/review`, body, idempotencyKey)
}

export function updateAllergy(
  patientId: string,
  allergyId: string,
  body: AllergyUpdateRequest,
  idempotencyKey?: string,
): Promise<AllergyProfileView> {
  return apiPatch<AllergyProfileView>(
    `/patients/${patientId}/allergies/${allergyId}`,
    body,
    idempotencyKey,
  )
}

export function listAllergyHistory(
  patientId: string,
  params?: AllergyHistoryQueryParams,
): Promise<PageResult<AllergyEventView>> {
  return apiGet<PageResult<AllergyEventView>>(`/patients/${patientId}/allergies/history`, {
    params: params ?? {},
  })
}
