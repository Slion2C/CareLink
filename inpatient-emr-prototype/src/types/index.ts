export type UserRole =
  | 'RESIDENT'
  | 'ATTENDING'
  | 'CHIEF'
  | 'NURSE'
  | 'HEAD_NURSE'
  | 'QC_OFFICER'
  | 'ADMIN'

export interface UserProfile {
  id: string
  name: string
  role: UserRole
  roleLabel: string
  title: string
  department: string
  permissions: string[]
}

export type AdmissionStatus = 'DRAFT' | 'SUBMITTED' | 'ACCEPTED' | 'WAIT_BED' | 'ADMITTED' | 'DISCHARGED' | 'CANCELLED'
export type InsuranceType = 'EMPLOYEE_MI' | 'RESIDENT_MI' | 'SELF_PAY' | 'COMMERCIAL' | 'CROSS_PROVINCE'

export type SeverityLevel = 'STABLE' | 'SERIOUS' | 'CRITICAL'

export const SEVERITY_LABEL: Record<SeverityLevel, string> = {
  STABLE: '稳定',
  SERIOUS: '病重',
  CRITICAL: '病危',
}

export interface AdmissionRecord {
  id: string
  admissionNo: string | null
  patientId: string
  patientName: string
  gender: '男' | '女'
  age: number
  department: string
  wardName: string
  bedCode: string | null
  diagnosis: string
  allergies: string[]
  priority: 'ROUTINE' | 'URGENT' | 'CRITICAL'
  nursingLevel: '特护' | 'I级' | 'II级' | 'III级'
  isolationLevel: '无' | '接触隔离' | '飞沫隔离' | '空气隔离'
  severity: SeverityLevel
  status: AdmissionStatus
  insuranceType?: InsuranceType
  insuranceOverridden?: boolean
  replacedByAdmissionNo?: string
  reissueReason?: string
  attendingDoctor: string
  submittedAt: string
  admittedAt: string | null
  sourceVisit: string
  idempotencyKey?: string
  greenChannel?: boolean
  missingInfoFlag?: boolean
}

export type BedStatus = 'AVAILABLE' | 'RESERVED' | 'OCCUPIED' | 'CLEANING' | 'MAINTENANCE' | 'DISABLED'

export interface BedInfo {
  id: string
  wardName: string
  roomNo: string
  bedCode: string
  bedType: 'FORMAL' | 'EXTRA'
  roomType: '双人间' | '三人间' | '单人间'
  genderLimit: '不限' | '男' | '女'
  isolationLevel: '无' | '接触隔离' | '飞沫隔离' | '空气隔离'
  dailyFee: number
  status: BedStatus
  lockVersion: number
  reserveExpireMinutes?: number
  patientName?: string
  admissionNo?: string
  note?: string
}

export interface BedCandidate {
  bedId: string
  bedCode: string
  wardName: string
  roomType: string
  dailyFee: number
  score: number
  hardConstraintsPassed: boolean
  reasons: string[]
  lockVersion: number
}

export interface IntentAction {
  id: string
  actionType: 'ORDER_DRAFT' | 'PATHWAY_ITEM' | 'EMR_GENERATE' | 'DISCHARGE_PREP'
  title: string
  detail: string
  basis: string
  confidence: number
  warnings: string[]
  selected: boolean
  status: 'PENDING' | 'CONFIRMED' | 'REJECTED'
}

export type OrderStatus = 'DRAFT' | 'PENDING_VERIFY' | 'ACTIVE' | 'RETURNED' | 'STOPPED' | 'COMPLETED' | 'CANCELLED'

export interface InpatientOrder {
  id: string
  admissionNo: string
  orderType: 'LONG' | 'STAT' | 'PRN'
  category: '药品' | '检验' | '检查' | '护理' | '治疗'
  content: string
  dosageFreq: string
  startTime: string
  days: number
  status: OrderStatus
  source: 'MANUAL' | 'AI_INTENT' | 'PATHWAY' | 'VERBAL_RESCUE'
  dailyPlanCount: number
  executedCount: number
  remainingCount: number
  highRisk?: boolean
  skinTestRequired?: boolean
  skinTestResult?: 'NEGATIVE' | 'POSITIVE' | 'PENDING'
  isVerbal?: boolean
  debtBypassFlag?: boolean
  rejectReason?: string
}

export type NursingTaskStatus = 'PENDING' | 'ASSIGNED' | 'IN_PROGRESS' | 'COMPLETED' | 'PARTIAL' | 'PATIENT_REFUSED' | 'DELAYED' | 'SKIPPED' | 'CANCELLED'

export interface NursingTask {
  id: string
  admissionNo: string
  patientName: string
  bedCode: string
  wardName: string
  shift: '白班' | '小夜' | '大夜'
  taskType: '输液' | '采血' | '给药' | '生命体征' | '护理评估'
  title: string
  plannedTime: string
  assignee: string
  status: NursingTaskStatus
  resultNote?: string
  points: number
  highRisk?: boolean
  doubleCheckBy?: string
}

export type EmrDocType = 'ADMISSION' | 'FIRST_COURSE' | 'WARD_ROUND' | 'RESCUE' | 'DISCHARGE' | 'SUMMARY'
export type GateStatus = 'READY_FOR_REVIEW' | 'REVIEW_REQUIRED' | 'BLOCKED'
export type EmrReviewStage = 'RESIDENT_DRAFT' | 'ATTENDING_REVIEW' | 'SIGNED' | 'ARCHIVED' | 'RETURNED_QC'

export interface EvidenceClaim {
  claimId: string
  claimText: string
  claimType: string
  sourceId: string
  sourceVersion: string
  ragDocVersion?: string
  supportStatus: 'DIRECTLY_SUPPORTED' | 'RULE_SUPPORTED' | 'MISSING' | 'CONFLICTED'
  reviewStatus: 'REVIEWED' | 'PENDING' | 'REVOKED'
  conflictType: 'NONE' | 'CONFLICT'
}

export interface EvidenceSummary {
  gate: GateStatus
  evidenceMode: 'AI' | 'RULE'
  validSourceCount: number
  claimCount: number
  supportedClaimCount: number
  reasonCodes: string[]
  claims: EvidenceClaim[]
}

export interface CrossSourceConflict {
  id: string
  sectionKey: string
  wrongText: string
  sourceLabel: string
  actualFact: string
  suggestedFix: string
  resolved: boolean
}

export interface EmrSection {
  key: string
  label: string
  required: boolean
  content: string
  aiAssisted: boolean
  sourceHint: string
}

export interface EmrDocument {
  id: string
  admissionNo: string
  docType: EmrDocType
  title: string
  version: number
  status: 'DRAFT' | 'SIGNED' | 'ARCHIVED'
  reviewStage: EmrReviewStage
  dueRule: string
  dueHoursLeft: number
  qcStatus: 'ON_TIME' | 'WARNING' | 'OVERDUE'
  creationSource: 'MANUAL' | 'AI_ASSISTED'
  updatedAt: string
  updatedBy: string
  signedAt?: string
  signedBy?: string
  contentHash?: string
  archiveNo?: string
  qcReturnReason?: string
  sections: EmrSection[]
  evidence: EvidenceSummary
  conflicts?: CrossSourceConflict[]
}

export interface DiffSegment {
  type: 'same' | 'del' | 'add'
  text: string
}

export interface EmrVersionItem {
  admissionNo: string
  docId: string
  docTitle: string
  version: number
  updatedAt: string
  updatedBy: string
  roleLabel: string
  source: 'MANUAL' | 'AI_ASSISTED'
  status: 'DRAFT' | 'SIGNED' | 'ARCHIVED' | 'SUPERSEDED'
  changeReason: string
  summaryDiff: string
  contentHash: string
  diffSegments?: DiffSegment[]
}

export interface ToolCallLog {
  id: string
  toolName: string
  admissionNo: string
  docId?: string
  docTitle: string
  confirmToken: string
  status: 'PENDING_CONFIRM' | 'SUCCEEDED' | 'FAILED' | 'BLOCKED' | 'SUPERSEDED'
  message: string
  archiveNo?: string
  calledAt: string
  operator: string
}

export interface CriticalValueAlert {
  id: string
  admissionNo: string
  patientName: string
  bedCode: string
  itemName: string
  valueText: string
  refRange: string
  reportedAt: string
  elapsedMinutes: number
  status: 'UNACKED' | 'ACKED' | 'CLOSED'
  actionNote?: string
  handledBy?: string
  handledAt?: string
}

export interface ChargeSummary {
  prepaid: number
  incurred: number
  pending: number
  settlementStatus: 'SETTLED' | 'SETTLEMENT_PENDING'
  lastSyncedAt: string
  debtWarning?: boolean
  drgHint?: string
  items: Array<{ id: string; category: string; name: string; qty: number; unitPrice: number; amount: number; selfPay?: boolean; status: 'SUBMITTED' | 'PENDING' | 'REFUND_PENDING' }>
}

export interface TimelineEvent {
  id: string
  stage: string
  time: string
  title: string
  detail: string
  sourceStatus: 'VERIFIED' | 'MISSING'
}

export type DischargeType = 'IMPROVED' | 'WITH_MEDS' | 'PENDING_LAB' | 'AGAINST_ADVICE' | 'TRANSFER' | 'DEATH'

export interface AdminConfigItem {
  id: string
  name: string
  code: string
  version: string
  scope: string
  status: 'ACTIVE' | 'DRAFT'
  updatedAt: string
}

export type RagSourceType = 'GUIDELINE' | 'DRUG_KB' | 'EMR_HISTORY' | 'QC_RULE'

export interface RagAbstractIndex {
  abstract: string
  department?: string
  icdCodes?: string[]
  riskTags?: string[]
  updatedAt: string
  version: string
}

export interface ClinicalSkill {
  id: string
  name: string
  abstract: string
  triggerKeywords: string[]
  ragScope: RagSourceType[]
  topK: number
  minScore: number
}

export interface RagChunk {
  id: string
  docTitle: string
  sourceType: RagSourceType
  index: RagAbstractIndex
  keywords: string[]
  excerpt: string
  authority: number
}

export interface RagRetrievalHit {
  chunk: RagChunk
  semanticScore: number
  keywordScore: number
  abstractScore: number
  finalScore: number
  rerankScore?: number
}

export interface RagRetrievalTrace {
  query: string
  matchedSkills: ClinicalSkill[]
  stage1CandidateCount: number
  totalChunkCount: number
  hits: RagRetrievalHit[]
  degraded: boolean
  rerankPending: boolean
}
