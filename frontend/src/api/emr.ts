import { apiGet, apiGetBlob, apiPost, apiPut, type BlobDownload } from './client'
import type { EmrTemplate } from './config'
import type { PageResult } from './paging'

export type { EmrTemplate }

export interface EmrSection {
  code: string
  title: string
  content: string
  fields?: unknown
  confidence?: number | null
  evidenceIds?: string[]
}

export interface EmrRecord {
  recordId: string
  recordNo: string
  emrCategory: string
  encounterId: string | null
  registrationId: string | null
  patientId: string
  recordType: string
  title: string
  recordDate: string
  recordSeq: number
  templateId: string
  templateVersion: string
  authorDoctorId: string
  departmentId: string
  status: string
  reviewStage: string
  dueRule: string | null
  dueAt: string | null
  qcStatus: string | null
  qcReturnReason: string | null
  qcRevisionNotice: boolean
  currentVersionId: string | null
  creationSource: string
  signedAt: string | null
  signedBy: string | null
  archivedAt: string | null
  version: number
  createdAt: string
}

export interface EmrPatientBox {
  patientId: string
  patientName: string | null
  encounterId: string
  inpatientNo: string
  wardId: string | null
  bedId: string | null
  wardName?: string | null
  bedNo?: string | null
  admissionDiagnosisName: string | null
  admissionTime: string | null
  status: string
  allergyStatus: string | null
  recordCount: number
  latestRecordDate: string | null
  latestRecordTitle: string | null
  latestRecordStatus: string | null
  latestRecordEmrCategory: string | null
}

export interface EmrTimelineItem {
  record: EmrRecord
  latestVersionNo: number
  sections: EmrSection[]
  unresolvedConflictCount?: number
  unresolvedConflictSummaries?: string[]
}

export interface PatientEmrTimeline {
  patientId: string
  patientName: string | null
  items: EmrTimelineItem[]
}

export interface EmrVersion {
  versionId: string
  recordId: string
  versionNo: number
  sections: EmrSection[]
  contentHash: string
  source: string
  changeReason: string | null
  versionStatus: string
  diffSegmentsJson?: unknown
  aiGenerationId: string | null
  basedOnVersionId: string | null
  createdBy: string | null
  createdAt: string
}

export interface EmrDiffChange {
  sectionCode: string
  fieldCode: string
  changeType: string
  before: unknown
  after: unknown
  sourceRefs: string[]
}

export interface EmrDiff {
  recordId: string
  fromVersion: number
  toVersion: number
  changes: EmrDiffChange[]
}

export interface EmrEvidence {
  evidenceId: string
  versionId: string
  sectionCode: string
  fieldCode: string | null
  sourceType: string
  sourceId: string | null
  sourceVersion: string | null
  excerpt: string | null
  confidence: number | null
  locator: string | null
  ragDocVersion: string | null
  supportStatus: string
  reviewStatus: string
}

export interface EmrConflict {
  conflictId: string
  recordId: string
  versionId: string
  sectionCode: string
  wrongText: string | null
  sourceLabel: string | null
  actualFact: string | null
  suggestedFix: string | null
  resolved: boolean
  resolvedBy: string | null
  resolvedAt: string | null
  createdAt: string
}

export interface ValidationIssue {
  code: string
  severity: string
  sectionCode: string | null
  fieldCode: string | null
  message: string
  blocking: boolean
}

export interface ValidationResult {
  recordId: string
  versionId: string
  valid: boolean
  blockingCount: number
  warningCount: number
  issues: ValidationIssue[]
}

export interface SignResult {
  recordId: string
  versionId: string
  signatureId: string
  status: string
  signedAt: string
  contentHash: string
}

export interface ArchiveResult {
  archiveId: string
  archiveNo: string
  recordId: string
  versionId: string
  contentHash: string
  archiveType: string
  status: string
  fileId: string | null
  toolCallId: string | null
  archivedAt: string
  supersededByArchiveId: string | null
  qcRevisionNotice: boolean
}

export interface ExportResult {
  exportId: string
  recordId: string
  versionId: string
  format: string
  fileName: string
  downloadUrl: string
  expiresAt: string
}

export interface EmrCreateInpatientBody {
  templateId: string
  recordType: string
  title: string
  recordDate: string
  recordSeq?: number
  creationSource?: string
}

export interface EmrCreateOutpatientBody extends EmrCreateInpatientBody {
  patientId: string
}

export function fetchEmrPatients(): Promise<EmrPatientBox[]> {
  return apiGet('/emr-patients')
}

export function fetchPatientEmrTimeline(patientId: string): Promise<PatientEmrTimeline> {
  return apiGet(`/patients/${encodeURIComponent(patientId)}/emr-timeline`)
}

export function fetchInpatientRecords(encounterId: string, page = 1, size = 50): Promise<PageResult<EmrRecord>> {
  return apiGet(`/encounters/${encounterId}/emr-records`, { params: { page, size } })
}

export function fetchOutpatientRecords(registrationId: string, page = 1, size = 50): Promise<PageResult<EmrRecord>> {
  return apiGet(`/outpatient-visits/${registrationId}/emr-records`, { params: { page, size } })
}

export function createInpatientRecord(encounterId: string, body: EmrCreateInpatientBody, idempotencyKey: string): Promise<EmrRecord> {
  return apiPost(`/encounters/${encounterId}/emr-records`, body, idempotencyKey)
}

export function createOutpatientRecord(registrationId: string, body: EmrCreateOutpatientBody, idempotencyKey: string): Promise<EmrRecord> {
  return apiPost(`/outpatient-visits/${registrationId}/emr-records`, body, idempotencyKey)
}

export function fetchEmrRecord(recordId: string): Promise<EmrRecord> {
  return apiGet(`/emr-records/${recordId}`)
}

export function saveEmrDraft(
  recordId: string,
  body: { baseVersionNo: number; sections: EmrSection[]; changeReason?: string },
  idempotencyKey: string,
): Promise<EmrRecord> {
  return apiPut(`/emr-records/${recordId}/draft`, body, idempotencyKey)
}

export function fetchEmrVersions(recordId: string): Promise<EmrVersion[]> {
  return apiGet(`/emr-records/${recordId}/versions`)
}

export function fetchEmrVersion(recordId: string, versionNo: number): Promise<EmrVersion> {
  return apiGet(`/emr-records/${recordId}/versions/${versionNo}`)
}

export function fetchEmrDiff(recordId: string, fromVersion: number, toVersion: number): Promise<EmrDiff> {
  return apiGet(`/emr-records/${recordId}/versions/diff`, { params: { fromVersion, toVersion } })
}

export function fetchEmrEvidence(recordId: string, versionNo?: number): Promise<EmrEvidence[]> {
  return apiGet(`/emr-records/${recordId}/evidence`, { params: versionNo == null ? {} : { versionNo } })
}

export function validateEmr(recordId: string, versionId: string): Promise<ValidationResult> {
  return apiPost(`/emr-records/${recordId}/validate`, { versionId })
}

export function submitEmrReview(recordId: string, version: number, idempotencyKey: string): Promise<EmrRecord> {
  return apiPost(`/emr-records/${recordId}/submit-review`, { version }, idempotencyKey)
}

export function withdrawEmrReview(recordId: string, version: number, idempotencyKey: string): Promise<EmrRecord> {
  return apiPost(`/emr-records/${recordId}/withdraw-review`, { version }, idempotencyKey)
}

export function signEmr(
  recordId: string,
  body: { versionId: string; attestation: string; reviewed: boolean; overrideReason?: string },
  idempotencyKey: string,
): Promise<SignResult> {
  return apiPost(`/emr-records/${recordId}/sign`, body, idempotencyKey)
}

export function amendEmr(
  recordId: string,
  body: { baseVersionNo: number; changeReason: string; sections: EmrSection[] },
  idempotencyKey: string,
): Promise<EmrRecord> {
  return apiPost(`/emr-records/${recordId}/amend`, body, idempotencyKey)
}

export function qcReturnEmr(
  recordId: string,
  body: { reason: string; version: number; expectedStatus?: string },
  idempotencyKey: string,
): Promise<EmrRecord> {
  return apiPost(`/emr-records/${recordId}/qc-return`, body, idempotencyKey)
}

export function fetchEmrConflicts(recordId: string): Promise<EmrConflict[]> {
  return apiGet(`/emr-records/${recordId}/conflicts`)
}

export function resolveEmrConflict(
  conflictId: string,
  body: { applySuggestedFix: boolean; note?: string; version: number },
  idempotencyKey: string,
): Promise<EmrConflict> {
  return apiPost(`/emr-conflicts/${conflictId}/resolve`, body, idempotencyKey)
}

export function archiveEmrRecord(
  recordId: string,
  body: { versionId: string; confirmationId: string; archiveType: string },
  idempotencyKey: string,
): Promise<ArchiveResult> {
  return apiPost(`/emr-records/${recordId}/archive`, body, idempotencyKey)
}

export function exportEmrRecord(
  recordId: string,
  body: { versionId: string; format: string; includeEvidence?: boolean },
  idempotencyKey: string,
): Promise<ExportResult> {
  return apiPost(`/emr-records/${recordId}/export`, body, idempotencyKey)
}

export function downloadEmrExport(exportId: string): Promise<BlobDownload> {
  return apiGetBlob(`/emr-exports/${exportId}/download`)
}

export function fetchEmrTemplates(recordType?: string): Promise<EmrTemplate[]> {
  return apiGet('/config/emr-templates', { params: { recordType, status: 'ACTIVE' } })
}
