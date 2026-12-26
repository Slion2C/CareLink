import { apiGet, apiPost } from './client'
import type { PageResult } from './paging'

export interface AdmissionApplication {
  applicationId: string
  applyNo: string
  patientId: string
  sourceType: string
  applicantDoctorId: string
  applicantDepartmentId: string
  targetDepartmentId: string
  admissionReason: string
  priority: string
  isolationRequired: boolean
  status: string
  createdAt: string
  updatedAt: string
  version: number
  sourceVisitId?: string | null
  preliminaryDiagnosisCode?: string | null
  preliminaryDiagnosisName?: string | null
  expectedCareLevelId?: string | null
  preferredRoomTypeId?: string | null
  isolationType?: string | null
  greenChannel?: boolean
  missingInfoFlag?: boolean
  severity?: string | null
  insuranceType?: string | null
  insuranceOverridden?: boolean
  currentEncounterId?: string | null
  submittedAt?: string | null
  acceptedAt?: string | null
  acceptedBy?: string | null
  rejectReason?: string | null
  rejectedAt?: string | null
  cancelReason?: string | null
  cancelledAt?: string | null
  sourceRegistrationId?: string | null
  patientName?: string | null
  applicantDoctorName?: string | null
  targetDepartmentName?: string | null
  expectedCareLevelName?: string | null
  preferredRoomTypeName?: string | null
}

export interface AdmissionQuery {
  patientId?: string
  status?: string
  targetDepartmentId?: string
  keyword?: string
  page?: number
  size?: number
}

export interface CreateAdmissionBody {
  patientId: string
  sourceType: string
  targetDepartmentId: string
  applicantDepartmentId: string
  admissionReason: string
  sourceVisitId?: string
  sourceRegistrationId?: string
  preliminaryDiagnosisCode?: string
  preliminaryDiagnosisName?: string
  priority?: string
  expectedCareLevelId?: string
  preferredRoomTypeId?: string
  isolationRequired?: boolean
  isolationType?: string
  greenChannel?: boolean
  missingInfoFlag?: boolean
  severity?: string
  insuranceType?: string
}

export interface TemporaryBedOptions {
  allowed: boolean
  overLimitRequiresChief: boolean
}

export interface PlacementRecommendationRequest {
  specialtyCode?: string
  preferCostEfficient?: boolean
  includeWorkload?: boolean
  roomTypePreferenceId?: string
}

export interface BedCandidate {
  rank: number
  bedId: string
  bedCode: string
  roomId: string
  roomNo: string
  wardId: string
  wardName?: string | null
  roomType?: string | null
  score: number
  reasons: string[]
  hardConstraints: string[]
  estimatedDailyFee?: number | null
}

export interface DoctorCandidate {
  rank: number
  doctorId: string
  doctorName: string
  departmentId: string
  title?: string | null
  specialtyMatch: string[]
  activePatientCount?: number | null
  score: number
  reasons: string[]
}

export interface PlacementRecommendation {
  applicationId: string
  bedRecommendationId: string
  doctorRecommendationId: string
  engine: string
  bedCandidates: BedCandidate[]
  doctorCandidates: DoctorCandidate[]
  residentDoctorRecommendationId?: string | null
  residentDoctorCandidates?: DoctorCandidate[]
  bedFull: boolean
  temporaryBedOptions: TemporaryBedOptions
  expiresAt?: string | null
  generatedAt?: string | null
}

export interface AcceptApplicationBody {
  targetWardId?: string
  preferredBedId?: string
  triageNote?: string
  reserveBed?: boolean
  attendingDoctorId?: string
  bedRecommendationId?: string
  doctorRecommendationId?: string
  residentDoctorId?: string
  residentDoctorRecommendationId?: string
}

export interface AdmissionAcceptResult {
  applicationId: string
  applyNo: string
  status: string
  inpatientNo: string
  encounterId: string
  encounterStatus: string
  wardId?: string | null
  roomId?: string | null
  bedId?: string | null
  bedAssignmentId?: string | null
  attendingDoctorId?: string | null
  doctorAssignmentId?: string | null
  residentDoctorId?: string | null
  residentAssignmentId?: string | null
}

export function fetchApplications(query?: AdmissionQuery): Promise<PageResult<AdmissionApplication>> {
  return apiGet<PageResult<AdmissionApplication>>('/admission-applications', { params: query })
}

export function fetchApplication(applicationId: string): Promise<AdmissionApplication> {
  return apiGet<AdmissionApplication>(`/admission-applications/${applicationId}`)
}

export function createApplication(body: CreateAdmissionBody, idempotencyKey: string): Promise<AdmissionApplication> {
  return apiPost<AdmissionApplication>('/admission-applications', body, idempotencyKey)
}

export function submitApplication(
  applicationId: string,
  version: number,
  idempotencyKey: string,
): Promise<AdmissionApplication> {
  return apiPost<AdmissionApplication>(`/admission-applications/${applicationId}/submit`, { version }, idempotencyKey)
}

export function fetchPlacementRecommendations(
  applicationId: string,
  body?: PlacementRecommendationRequest,
  idempotencyKey?: string,
): Promise<PlacementRecommendation> {
  return apiPost<PlacementRecommendation>(
    `/admission-applications/${applicationId}/placement-recommendations`,
    body ?? {},
    idempotencyKey,
  )
}

export function acceptApplication(
  applicationId: string,
  body: AcceptApplicationBody,
  idempotencyKey: string,
): Promise<AdmissionAcceptResult> {
  return apiPost<AdmissionAcceptResult>(`/admission-applications/${applicationId}/accept`, body, idempotencyKey)
}

export function rejectApplication(
  applicationId: string,
  body: { reason: string; version?: number; expectedStatus?: string },
  idempotencyKey: string,
): Promise<AdmissionApplication> {
  return apiPost<AdmissionApplication>(`/admission-applications/${applicationId}/reject`, body, idempotencyKey)
}

export function cancelApplication(
  applicationId: string,
  body: { reason: string; version?: number; expectedStatus?: string },
  idempotencyKey: string,
): Promise<AdmissionApplication> {
  return apiPost<AdmissionApplication>(`/admission-applications/${applicationId}/cancel`, body, idempotencyKey)
}
