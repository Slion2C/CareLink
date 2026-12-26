import { apiGet, apiPost } from './client'
import type { BedResource } from './config'
import type { PageResult } from './paging'
import type { Encounter, TransferEncounterBody } from './encounters'

export interface BedAvailabilityQuery {
  departmentId?: string
  wardId?: string
  roomTypeId?: string
  careLevelId?: string
  isolationRequired?: boolean
  page?: number
  size?: number
}

export interface BedRecommendationRequest {
  careLevelId?: string
  roomTypePreferenceId?: string
  isolationRequired?: boolean
  isolationType?: string
  preferCostEfficient?: boolean
  expectedAdmissionTime?: string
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

export interface BedRecommendation {
  recommendationId: string
  encounterId: string
  engine: string
  candidates: BedCandidate[]
  expiresAt?: string | null
  confidence?: number | null
  generatedAt?: string | null
}

export interface TransferRecommendationRequest {
  preferCostEfficient?: boolean
  includeAddBed?: boolean
}

export interface TransferDoctorCandidate {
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

export interface TransferCandidate {
  rank: number
  bedId: string
  bedCode: string
  roomId: string
  roomNo: string
  wardId: string
  wardName: string
  departmentId: string
  sameDepartment: boolean
  sameWard: boolean
  roomType?: string | null
  score: number
  reasons: string[]
  estimatedDailyFee?: number | null
  dailyFeeDelta?: number | null
  requiresChiefApproval: boolean
  doctorCandidates: TransferDoctorCandidate[]
}

export interface TransferAddBedOption {
  wardId: string
  wardName: string
  departmentId: string
  roomId: string
  roomNo: string
  canAdd: boolean
  requiresChiefApproval: boolean
  reason: string
  /** 临时床拟收日费（未单独定价时回退标准床价）。 */
  estimatedDailyFee?: number | null
  /** 该病房房型标准床日费。 */
  standardDailyFee?: number | null
  /** 拟收日费与标准床日费的差价（正数表示加床更贵）。 */
  dailyFeeDelta?: number | null
}

export interface TransferRecommendation {
  recommendationId: string
  encounterId: string
  /** 排序来源：RULE 规则（含 AI 同序）/ HYBRID 智能（AI 异序）/ NONE 无候选。 */
  engine: 'RULE' | 'HYBRID' | 'NONE'
  currentWardId?: string | null
  currentWardName?: string | null
  currentDailyFee?: number | null
  candidates: TransferCandidate[]
  addBedOptions: TransferAddBedOption[]
  expiresAt?: string | null
  generatedAt?: string | null
}

export interface AssignBedBody {
  bedId: string
  assignmentType?: string
  recommendationId?: string
  reason?: string
  version?: number
}

export interface BedAssignment {
  assignmentId: string
  encounterId: string
  bedId: string
  wardId: string
  roomId: string
  assignmentType: string
  status: string
  recommendationId?: string | null
  approvalLevel?: string | null
  secondaryApprovedBy?: string | null
  secondaryApprovedAt?: string | null
  reason?: string | null
  assignedBy?: string | null
  reservedAt?: string | null
  startedAt?: string | null
  endedAt?: string | null
}

export interface TemporaryBedBody {
  roomId: string
  bedCode: string
  reason: string
  expectedReleaseDate?: string
  dailyFee?: number
}

export function fetchWardBeds(
  wardId: string,
  query?: { status?: string; roomTypeId?: string; bedType?: string },
): Promise<BedResource[]> {
  return apiGet<BedResource[]>(`/wards/${wardId}/beds`, { params: query })
}

export function fetchBedAvailability(query?: BedAvailabilityQuery): Promise<PageResult<BedResource>> {
  return apiGet<PageResult<BedResource>>('/bed-availability', { params: query })
}

export function recommendBeds(
  encounterId: string,
  body: BedRecommendationRequest,
  idempotencyKey: string,
): Promise<BedRecommendation> {
  return apiPost<BedRecommendation>(`/encounters/${encounterId}/bed-recommendations`, body, idempotencyKey)
}

export function recommendTransfer(
  encounterId: string,
  body: TransferRecommendationRequest,
  idempotencyKey: string,
): Promise<TransferRecommendation> {
  return apiPost<TransferRecommendation>(
    `/encounters/${encounterId}/transfer-recommendations`,
    body,
    idempotencyKey,
  )
}

export function assignBed(
  encounterId: string,
  body: AssignBedBody,
  idempotencyKey: string,
): Promise<BedAssignment> {
  return apiPost<BedAssignment>(`/encounters/${encounterId}/bed-assignments`, body, idempotencyKey)
}

export function releaseBed(
  assignmentId: string,
  body: { reason: string; version?: number; expectedStatus?: string },
  idempotencyKey: string,
): Promise<BedAssignment> {
  return apiPost<BedAssignment>(`/bed-assignments/${assignmentId}/release`, body, idempotencyKey)
}

export function createTemporaryBed(
  wardId: string,
  body: TemporaryBedBody,
  idempotencyKey: string,
): Promise<BedResource> {
  return apiPost<BedResource>(`/wards/${wardId}/temporary-beds`, body, idempotencyKey)
}

export function transferEncounter(
  encounterId: string,
  body: TransferEncounterBody,
  idempotencyKey: string,
): Promise<Encounter> {
  return apiPost<Encounter>(`/encounters/${encounterId}/transfer`, body, idempotencyKey)
}
