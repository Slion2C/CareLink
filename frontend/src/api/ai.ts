import { apiGet, apiInternalPost, apiPost } from './client'

const DEGRADED_MODEL_NAMES = new Set(['stub', 'rule', 'local-stub', 'unknown', 'none'])

/**
 * 模型展示名统一来源（与后端 AiModelNames 对齐）：真实模型显示原始标识，
 * 模拟桩/规则降级统一标「规则/模拟降级」，无标识标「模型待确定」。
 */
export function modelDisplayLabel(modelName?: string | null): string {
  const raw = modelName?.trim()
  if (!raw) return '模型待确定'
  return DEGRADED_MODEL_NAMES.has(raw.toLowerCase()) ? '规则/模拟降级' : raw
}

/** 毫秒耗时转秒展示（一位小数）；非法/负值按 0 处理，避免出现异常大秒数。 */
export function formatDurationSeconds(durationMs?: number | string | null): string {
  // 后端 long 统一序列化为字符串（如 "1919"），须先转数值，否则耗时恒显示 0.0s
  const value = typeof durationMs === 'string' ? Number(durationMs) : durationMs
  const ms = typeof value === 'number' && Number.isFinite(value) && value > 0 ? value : 0
  return (ms / 1000).toFixed(1)
}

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

/** 确认意图时按 actionId 覆盖动作参数（如批量医嘱草稿的频次/疗程天数）。 */
export type IntentConfirmOverrides = Record<
  string,
  { frequencyCode?: string; durationDays?: number; unitPrice?: number; unit?: string }
>

export function confirmIntent(
  intentId: string,
  selectedActionIds: string[],
  idempotencyKey: string,
  overrides?: IntentConfirmOverrides | null,
): Promise<IntentResult> {
  return apiPost(
    `/ai/intents/${intentId}/confirm`,
    { selectedActionIds, overrides: overrides ?? null },
    idempotencyKey,
  )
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
