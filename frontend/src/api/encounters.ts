import { apiGet, apiPost } from './client'
import type { PageResult } from './paging'
import type { BedAssignment } from './beds'

export interface Encounter {
  encounterId: string
  inpatientNo: string
  /** 患者姓名（后端补齐后返回；缺失时前端以住院号兜底，不显示内部编号）。 */
  patientName?: string | null
  applicationId: string
  patientId: string
  status: string
  admittingDepartmentId: string
  wardId?: string | null
  roomId?: string | null
  bedId?: string | null
  attendingDoctorId?: string | null
  residentDoctorId?: string | null
  primaryNurseId?: string | null
  attendingDoctorName?: string | null
  residentDoctorName?: string | null
  primaryNurseName?: string | null
  careLevelId?: string | null
  insuranceType?: string | null
  severity?: string | null
  admissionType: string
  admissionDiagnosisCode?: string | null
  admissionDiagnosisName?: string | null
  admissionTime?: string | null
  expectedDischargeDate?: string | null
  dischargeTime?: string | null
  replacedByEncounterId?: string | null
  reissueReason?: string | null
  version: number
  createdAt: string
  sourceRegistrationId?: string | null
}

export interface EncounterQuery {
  status?: string
  wardId?: string
  departmentId?: string
  attendingDoctorId?: string
  keyword?: string
  page?: number
  size?: number
}

export interface AdmitEncounterBody {
  admissionTime?: string
  attendingDoctorId?: string
  residentDoctorId?: string
  careLevelId?: string
  bedId?: string
  version?: number
}

export interface TransferEncounterBody {
  targetDepartmentId?: string
  targetWardId?: string
  targetRoomId?: string
  targetBedId?: string
  reason: string
  version: number
  /** 调配时可选转交的目标责任医生；不传表示不转交 */
  targetAttendingDoctorId?: string
  /** 本次调配依据的推荐编号，用于操作审计留痕 */
  recommendationId?: string
}

export interface TimelineEvent {
  eventId: string
  eventType: string
  occurredAt: string
  title: string
  summary?: string | null
  sourceType?: string | null
  sourceId?: string | null
  actorId?: string | null
}

export interface InpatientSummary {
  encounterId: string
  inpatientNo: string
  patientId: string
  status: string
  admissionTime?: string | null
  dischargeTime?: string | null
  currentDiagnosis?: string[]
  dischargeDiagnosis?: string[]
  orders?: unknown[]
  emrRecords?: unknown[]
  timeline?: TimelineEvent[]
  generatedAt: string
  generatedBy?: string
}

export interface DoctorAssignment {
  assignmentId: string
  encounterId: string
  doctorId: string
  doctorName?: string | null
  role: string
  status: string
  source?: string | null
  assignedBy?: string | null
  assignedAt?: string | null
  endedAt?: string | null
  version: number
  reason?: string | null
  confirmedAt?: string | null
  rejectedAt?: string | null
  rejectReason?: string | null
}

export interface DoctorRecommendationRequest {
  departmentId?: string
  specialtyCode?: string
  includeWorkload?: boolean
}

export interface DoctorCandidate {
  rank: number
  doctorId: string
  doctorName?: string | null
  departmentId: string
  title?: string | null
  specialtyMatch: string[]
  activePatientCount?: number | null
  score: number
  reasons: string[]
}

export interface DoctorRecommendation {
  recommendationId: string
  encounterId: string
  candidates: DoctorCandidate[]
  expiresAt?: string | null
  confidence?: number | null
}

export interface DoctorAssignmentBody {
  doctorId: string
  role: string
  recommendationId?: string
  workloadSnapshot?: number
}

/** 各页患者列表统一上限：工作台/床位/会诊/护理评估/出院/医嘱/病历/QC 均取同一上限，
 * 配合后端床位序排序，保证各页可见集合一致、不因 20/50 截断不一致丢患者。 */
export const PATIENT_LIST_PAGE_SIZE = 50

export function fetchEncounters(query?: EncounterQuery): Promise<PageResult<Encounter>> {
  return apiGet<PageResult<Encounter>>('/encounters', { params: query })
}

export function fetchEncounter(encounterId: string): Promise<Encounter> {
  return apiGet<Encounter>(`/encounters/${encounterId}`)
}

export function admitEncounter(
  encounterId: string,
  body: AdmitEncounterBody,
  idempotencyKey: string,
): Promise<Encounter> {
  return apiPost<Encounter>(`/encounters/${encounterId}/admit`, body, idempotencyKey)
}

export function transferEncounter(
  encounterId: string,
  body: TransferEncounterBody,
  idempotencyKey: string,
): Promise<Encounter> {
  return apiPost<Encounter>(`/encounters/${encounterId}/transfer`, body, idempotencyKey)
}

export function fetchBedAssignments(encounterId: string): Promise<BedAssignment[]> {
  return apiGet<BedAssignment[]>(`/encounters/${encounterId}/bed-assignments`)
}

export function fetchEncounterBedAssignments(encounterId: string): Promise<BedAssignment[]> {
  return fetchBedAssignments(encounterId)
}

export function fetchTimeline(
  encounterId: string,
  query?: { from?: string; to?: string; eventType?: string; page?: number; size?: number },
): Promise<PageResult<TimelineEvent>> {
  return apiGet<PageResult<TimelineEvent>>(`/encounters/${encounterId}/timeline`, { params: query })
}

export function fetchSummary(encounterId: string): Promise<InpatientSummary> {
  return apiGet<InpatientSummary>(`/encounters/${encounterId}/summary`)
}

export function reissueInpatientNo(
  encounterId: string,
  body: { reason: string; version?: number; expectedStatus?: string },
  idempotencyKey: string,
): Promise<Encounter> {
  return apiPost<Encounter>(`/encounters/${encounterId}/reissue-inpatient-no`, body, idempotencyKey)
}

export function recommendDoctors(
  encounterId: string,
  body: DoctorRecommendationRequest,
  idempotencyKey: string,
): Promise<DoctorRecommendation> {
  return apiPost<DoctorRecommendation>(`/encounters/${encounterId}/doctor-recommendations`, body, idempotencyKey)
}

export function assignDoctor(
  encounterId: string,
  body: DoctorAssignmentBody,
  idempotencyKey: string,
): Promise<DoctorAssignment> {
  return apiPost<DoctorAssignment>(`/encounters/${encounterId}/doctor-assignments`, body, idempotencyKey)
}

export function acceptDoctorAssignment(
  assignmentId: string,
  body: { version?: number },
  idempotencyKey: string,
): Promise<DoctorAssignment> {
  return apiPost<DoctorAssignment>(`/doctor-assignments/${assignmentId}/accept`, body, idempotencyKey)
}

/** 主任确认待生效的医生分配（PENDING → ACTIVE）。 */
export function confirmDoctorAssignment(
  assignmentId: string,
  body: { version?: number },
  idempotencyKey: string,
): Promise<DoctorAssignment> {
  return apiPost<DoctorAssignment>(`/doctor-assignments/${assignmentId}/confirm`, body, idempotencyKey)
}

/** 被分配医生拒接待确认分配（原因必填，留痕后重新分配）。 */
export function rejectDoctorAssignment(
  assignmentId: string,
  body: { reason: string; version?: number },
  idempotencyKey: string,
): Promise<DoctorAssignment> {
  return apiPost<DoctorAssignment>(`/doctor-assignments/${assignmentId}/reject`, body, idempotencyKey)
}

export function fetchDoctorAssignments(encounterId: string): Promise<DoctorAssignment[]> {
  return apiGet<DoctorAssignment[]>(`/encounters/${encounterId}/doctor-assignments`)
}
