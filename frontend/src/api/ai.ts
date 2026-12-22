import { apiGet, apiInternalPost, apiPost } from './client'

export interface GenerateEmrRequest {
  recordType: string
  templateCode: string
  recordDate: string
  instruction?: string
  existingRecordId?: string
  additionalSourceIds?: string[]
}

export interface GenerationTask {
  generationId: string
  generationNo: string
  encounterId: string | null
  recordId: string | null
  recordType: string
  status: string
  progressStage: string | null
  progressPercent: number | null
  resultVersionId: string | null
  errorCode: string | null
  errorMessage: string | null
  modelName: string | null
  tokenIn: number | null
  tokenOut: number | null
  durationMs: number | null
  startedAt: string | null
  finishedAt: string | null
  createdAt: string
  consultationId?: string | null
  emrCategory?: string | null
  registrationId?: string | null
  version?: number
}

export interface IntentAction {
  actionId: string
  type: string
  label: string
  confidence: number
  requiresConfirmation: boolean
  evidence: string[]
  parameters: Record<string, unknown>
}

export interface IntentResult {
  intentId: string
  encounterId: string
  status: string
  actions: IntentAction[]
  expiresAt: string
  createdAt: string
  version?: number
}

export interface AiRecommendation {
  recommendationId: string
  encounterId: string | null
  applicationId: string | null
  orderId: string | null
  recommendationType: string
  status: string
  engine: string | null
  modelName: string | null
  promptVersion: string | null
  inputSummary: unknown
  candidates: unknown
  recommended: unknown
  explanation: string | null
  confidence: number | null
  expiresAt: string | null
  acceptedBy: string | null
  acceptedAt: string | null
  acceptedResultId: string | null
}

export interface ToolExecutionResult {
  toolName: string
  status: string
  result: unknown
  requiresConfirmation: boolean
  confirmationId: string | null
  toolCallId: string | null
  message: string | null
}

export interface EmrHistorySourceItem {
  recordId: string
  recordType?: string | null
  recordDate?: string | null
  title?: string | null
  status?: string | null
  excerpt?: string | null
  visitOrder?: number
  recencyRank?: number
  detailTier?: 'DETAILED' | 'SUMMARY' | 'BRIEF'
}

export interface EmrHistoryToolPayload {
  patientId?: string | null
  allergyStatus?: string | null
  synthesisMode?: string | null
  modelVersion?: string | null
  degradedReason?: string | null
  suggestedPastHistory?: string | null
  sources?: EmrHistorySourceItem[]
  warnings?: string[]
  items?: unknown[]
  [key: string]: unknown
}

export interface EmrHistoryToolRequestBody {
  encounterId?: string | null
  args: {
    patientId?: string
    encounterId?: string
    registrationId?: string
    synthesizePastHistory?: string
  }
}

export function executeEmrHistoryTool(
  body: EmrHistoryToolRequestBody,
  idempotencyKey: string,
): Promise<ToolExecutionResult> {
  return apiInternalPost(
    '/internal/inpatient/v1/ai/tools/get_emr_history:execute',
    body,
    idempotencyKey,
  )
}

export function startEncounterGeneration(
  encounterId: string,
  body: GenerateEmrRequest,
  idempotencyKey: string,
): Promise<GenerationTask> {
  return apiPost(`/encounters/${encounterId}/ai/emr-generations`, body, idempotencyKey)
}

export function startConsultationGeneration(
  consultationId: string,
  body: GenerateEmrRequest,
  idempotencyKey: string,
): Promise<GenerationTask> {
  return apiPost(`/consultations/${consultationId}/ai/emr-generations`, body, idempotencyKey)
}

export function fetchGeneration(generationId: string): Promise<GenerationTask> {
  return apiGet(`/ai/emr-generations/${generationId}`)
}

export const fetchEmrGeneration = fetchGeneration

export function cancelGeneration(generationId: string, version: number, idempotencyKey: string): Promise<GenerationTask> {
  return apiPost(`/ai/emr-generations/${generationId}/cancel`, { version, comment: '医生取消生成' }, idempotencyKey)
}

export function parseIntent(encounterId: string, utterance: string, contextRecordId: string | null, idempotencyKey: string): Promise<IntentResult> {
  return apiPost(`/encounters/${encounterId}/ai/intents`, { utterance, contextRecordId }, idempotencyKey)
}

export function fetchIntent(intentId: string): Promise<IntentResult> {
  return apiGet(`/ai/intents/${intentId}`)
}

export function confirmIntent(intentId: string, selectedActionIds: string[], idempotencyKey: string): Promise<IntentResult> {
  return apiPost(`/ai/intents/${intentId}/confirm`, { selectedActionIds, overrides: null }, idempotencyKey)
}

export function rejectIntent(
  intentId: string,
  body: { reason: string; version: number; expectedStatus: 'PARSED' },
  idempotencyKey: string,
): Promise<IntentResult> {
  return apiPost(`/ai/intents/${intentId}/reject`, body, idempotencyKey)
}

export function preReviewOrder(encounterId: string, orderId: string, focus: string, idempotencyKey: string): Promise<AiRecommendation> {
  return apiPost(`/encounters/${encounterId}/ai/order-pre-reviews`, { orderId, focus }, idempotencyKey)
}

export function proposeEmrArchiveTool(
  body: { encounterId?: string | null; args: { recordId: string; versionId: string; archiveType: string } },
  idempotencyKey: string,
): Promise<ToolExecutionResult> {
  return apiInternalPost('/internal/inpatient/v1/ai/tools/propose_emr_archive:execute', body, idempotencyKey)
}
