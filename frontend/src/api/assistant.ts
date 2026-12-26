import { apiGet, apiPost, apiStream } from './client'

/** 助手写端点幂等键：每次用户动作生成新键，网络重试由调用方复用同一键。 */
function assistantWriteKey(): string {
  const random = globalThis.crypto?.randomUUID?.() ?? `${Date.now()}${Math.random()}`
  return `asst${random}`.replace(/[^A-Za-z0-9]/g, '').slice(0, 64)
}

export interface AssistantStep {
  tool: string
  argsSummary: string
  resultSummary: string
  durationMs: number | string
}

export interface AssistantTurn {
  role: string
  text: string
  createdAt?: string | null
  steps?: AssistantStep[]
  cotOpen?: boolean
  modelName?: string | null
  stopped?: boolean
}

export interface AssistantAction {
  type: string
  navigateTo: string
  label: string
  payload: Record<string, string>
  confirmToken?: string | null
  confirmSummary?: string | null
}

export interface AssistantChatReply {
  reply: string
  toolUsed?: string | null
  history: AssistantTurn[]
  sessionId: string
  navigateTo?: string | null
  action?: AssistantAction | null
  encounterId?: string | null
  steps?: AssistantStep[]
  modelName?: string | null
}

export interface AssistantSessionInfo {
  sessionId: string
  title: string
  turnCount: number
  encounterId?: string | null
  updatedAt?: string | null
}

export interface AssistantAuditEntry {
  userId: string
  toolName: string
  message: string
  reply: string
  status: string
  durationMs: number | null
  startedAt: string
}

export interface AssistantChatStreamBody {
  message: string
  wardId?: string
  sessionId?: string
  encounterId?: string
}

export interface AssistantStreamOptions {
  signal?: AbortSignal
}

export function fetchAssistantSessions(): Promise<AssistantSessionInfo[]> {
  return apiGet<AssistantSessionInfo[]>('/ai/assistant/sessions')
}

export function openAssistantSession(id: string): Promise<AssistantChatReply> {
  return apiGet<AssistantChatReply>(`/ai/assistant/sessions/${id}`)
}

export function streamAssistantChat(
  body: AssistantChatStreamBody,
  onEvent: (event: string, data: unknown) => void,
  options?: AssistantStreamOptions,
): Promise<void> {
  return apiStream('/ai/assistant/chat/stream', body, onEvent, options)
}

export interface AssistantConfirmResult {
  ok: boolean
  message: string
  navigateTo?: string | null
  actionLabel?: string | null
}

export function confirmAssistantAction(token: string, reason?: string): Promise<AssistantConfirmResult> {
  return apiPost<AssistantConfirmResult>('/ai/assistant/action/confirm', {
    token,
    reason,
  }, assistantWriteKey())
}

export function fetchAssistantMemories(): Promise<string[]> {
  return apiGet<string[]>('/ai/assistant/memory')
}

export function updateAssistantMemory(oldEntry: string, newEntry: string): Promise<boolean> {
  return apiPost<boolean>('/ai/assistant/memory/update', { oldEntry, newEntry }, assistantWriteKey())
}

export function deleteAssistantMemory(oldEntry: string): Promise<boolean> {
  return apiPost<boolean>('/ai/assistant/memory/delete', { oldEntry }, assistantWriteKey())
}

export function fetchAssistantAudits(limit = 30): Promise<AssistantAuditEntry[]> {
  return apiGet<AssistantAuditEntry[]>(`/ai/assistant/audit?limit=${limit}`)
}
