import { ElMessage } from 'element-plus'
import type { GenerationTask } from '../api/ai'
import { ApiError } from '../api/client'
import { InpatientErrorCode } from '../types/api'
import { humanizeErrorMessage, toUserErrorMessage } from '../utils/userErrorMessage'

const OUTPATIENT_RECORD_TYPES = new Set(['OUTPATIENT_INITIAL', 'OUTPATIENT_FOLLOWUP', 'EMERGENCY_NOTE'])
const TERMINAL_GENERATION = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED'])

export interface AsyncScope {
  seq: number
  disposed: boolean
}

export function createAsyncScope(): AsyncScope {
  return { seq: 0, disposed: false }
}

export function nextAsyncToken(scope: AsyncScope): number {
  scope.seq += 1
  return scope.seq
}

export function disposeAsyncScope(scope: AsyncScope): void {
  scope.disposed = true
  scope.seq += 1
}

export function asyncScopeAllows(scope: AsyncScope, token: number, sameContext: boolean): boolean {
  return scope.disposed === false && scope.seq === token && sameContext
}

export function commitIfCurrent<T>(
  scope: AsyncScope,
  token: number,
  sameContext: boolean,
  write: () => T,
): T | undefined {
  if (!asyncScopeAllows(scope, token, sameContext)) {
    return undefined
  }
  return write()
}

export function toErrorMessage(error: unknown, fallback: string): string {
  return toUserErrorMessage(error, fallback)
}

export function safeMessage(kind: 'success' | 'warning' | 'error', message: string): void {
  const text = kind === 'success' ? message : humanizeErrorMessage(message, null, message)
  try {
    if (kind === 'success') {
      ElMessage.success(text)
    } else if (kind === 'warning') {
      ElMessage.warning(text)
    } else {
      ElMessage.error(text)
    }
  } catch {
    // 节点测试或未挂载消息容器时，调用方仍保留 errorMessage。
  }
}

export function templatesForConsultationTrack<T extends { recordType: string }>(
  templates: readonly T[],
  category: 'INPATIENT' | 'OUTPATIENT',
): T[] {
  return templates.filter((item) => {
    const outpatient = OUTPATIENT_RECORD_TYPES.has(item.recordType)
    return category === 'OUTPATIENT' ? outpatient : !outpatient
  })
}

export function requireInpatientEncounterId(category: string, encounterId: string | null | undefined): string | null {
  if (category !== 'INPATIENT') {
    return null
  }
  const id = (encounterId ?? '').trim()
  return id.length > 0 ? id : null
}

export function inpatientAiBlockMessage(category: string, encounterId: string | null | undefined): string | null {
  if (requireInpatientEncounterId(category, encounterId)) {
    return null
  }
  if (category !== 'INPATIENT') {
    return '门诊病历不能发起住院 AI 生成、意图解析或医嘱预审'
  }
  return '请先填写住院编号'
}

export function rejectIntentBody(intent: { version?: number | null }, reason: string): {
  reason: string
  version: number
  expectedStatus: 'PARSED'
} {
  return {
    reason,
    version: typeof intent.version === 'number' ? intent.version : 0,
    expectedStatus: 'PARSED',
  }
}

export function cancelVersionOf(task: { status: string; version?: number | null }): number {
  return typeof task.version === 'number' ? task.version : (task.status === 'RUNNING' ? 1 : 0)
}

export function isTerminalGeneration(status: string): boolean {
  return TERMINAL_GENERATION.has(status)
}

export interface CancelGenerationIO {
  fetchTask: (generationId: string) => Promise<GenerationTask>
  cancelTask: (generationId: string, version: number, idempotencyKey: string) => Promise<GenerationTask>
  nextKey: () => string
  resetKey: () => void
  stillCurrent: () => boolean
  applyTask: (task: GenerationTask) => void
  fail: (message: string) => void
  stopPoll: () => void
}

export async function runCancelGeneration(generationId: string, io: CancelGenerationIO): Promise<void> {
  try {
    const latest = await io.fetchTask(generationId)
    if (!io.stillCurrent()) {
      return
    }
    if (isTerminalGeneration(latest.status)) {
      io.applyTask(latest)
      io.stopPoll()
      return
    }
    await cancelOnce(latest, false)
  } catch (error) {
    if (!io.stillCurrent()) {
      return
    }
    io.fail(toErrorMessage(error, '取消生成失败'))
  }

  async function cancelOnce(task: GenerationTask, retried: boolean): Promise<void> {
    const key = io.nextKey()
    try {
      const cancelled = await io.cancelTask(task.generationId, cancelVersionOf(task), key)
      if (!io.stillCurrent()) {
        return
      }
      io.resetKey()
      io.applyTask(cancelled)
      io.stopPoll()
    } catch (error) {
      if (!io.stillCurrent()) {
        return
      }
      if (!isVersionConflict(error)) {
        throw error
      }
      const again = await io.fetchTask(generationId)
      if (!io.stillCurrent()) {
        return
      }
      if (again.status === 'RUNNING' && !retried) {
        io.resetKey()
        await cancelOnce(again, true)
        return
      }
      if (isTerminalGeneration(again.status)) {
        io.applyTask(again)
        io.stopPoll()
        return
      }
      io.fail('生成任务版本已变化，取消未完成，请刷新后重试')
    }
  }
}

function isVersionConflict(error: unknown): boolean {
  return error instanceof ApiError
    && (error.code === InpatientErrorCode.VERSION_CONFLICT || error.code === 409)
}

export interface ArchiveBinding {
  archiveType: 'PDF' | 'JSON'
  boundType: '' | 'PDF' | 'JSON'
  confirmationId: string
  toolCallId: string
}

export function emptyArchiveBinding(): ArchiveBinding {
  return { archiveType: 'PDF', boundType: '', confirmationId: '', toolCallId: '' }
}

export function clearArchiveBinding(state: ArchiveBinding, type: 'PDF' | 'JSON'): ArchiveBinding {
  return { archiveType: type, boundType: '', confirmationId: '', toolCallId: '' }
}

export function bindArchiveToken(
  state: ArchiveBinding,
  requested: 'PDF' | 'JSON',
  confirmationId: string | null | undefined,
  toolCallId: string | null | undefined,
): ArchiveBinding {
  const confirmation = (confirmationId ?? '').trim()
  const toolCall = (toolCallId ?? '').trim()
  if (state.archiveType !== requested || confirmation.length === 0 || toolCall.length === 0) {
    return { ...state, boundType: '', confirmationId: '', toolCallId: '' }
  }
  return { ...state, boundType: requested, confirmationId: confirmation, toolCallId: toolCall }
}

export function polledEmrLocation(
  scope: AsyncScope,
  token: number,
  sameContext: boolean,
  saved: {
    emrCategory: string
    encounterId?: string | null
    registrationId?: string | null
    emrRecordId?: string | null
  },
  task: { recordId?: string | null },
): { path: '/emr'; query: Record<string, string> } | null {
  if (!asyncScopeAllows(scope, token, sameContext)) {
    return null
  }
  return {
    path: '/emr',
    query: {
      category: saved.emrCategory,
      encounterId: saved.encounterId ?? '',
      registrationId: saved.registrationId ?? '',
      recordId: task.recordId ?? saved.emrRecordId ?? '',
    },
  }
}
