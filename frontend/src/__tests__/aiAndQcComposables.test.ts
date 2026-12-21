import { describe, expect, it, vi } from 'vitest'
import { ApiError } from '../api/client'
import type { GenerationTask } from '../api/ai'
import {
  cancelVersionOf,
  commitIfCurrent,
  createAsyncScope,
  disposeAsyncScope,
  inpatientAiBlockMessage,
  nextAsyncToken,
  rejectIntentBody,
  requireInpatientEncounterId,
  runCancelGeneration,
  toErrorMessage,
} from '../composables/clinicalAsync'
import { filterQcRows, qcKpis, qcMatchLabel, qcReturnBlockedReason, type QcRow } from '../composables/useQualityControl'
import { emptyWriteKey, resetWriteKey, stableWriteKey } from '../utils/stableWriteKey'
import { readFileSync } from 'node:fs'

const rows: QcRow[] = [
  {
    encounterId: '1',
    inpatientNo: 'IP001',
    patientId: '10001',
    wardId: 'W1',
    recordId: 'R1',
    recordNo: 'EMR1',
    recordType: 'ADMISSION',
    title: '入院记录',
    status: 'PENDING_SIGN',
    unresolvedConflicts: 2,
    version: 1,
    qcRevisionNotice: false,
  },
  {
    encounterId: '2',
    inpatientNo: 'IP002',
    patientId: '10002',
    wardId: 'W1',
    recordId: 'R2',
    recordNo: 'EMR2',
    recordType: 'DISCHARGE',
    title: '出院记录',
    status: 'ARCHIVED',
    unresolvedConflicts: 0,
    version: 3,
    qcRevisionNotice: true,
  },
  {
    encounterId: '3',
    inpatientNo: 'IP003',
    patientId: '10003',
    wardId: 'W2',
    recordId: 'R3',
    recordNo: 'EMR3',
    recordType: 'DAILY_COURSE',
    title: '日常病程',
    status: 'RETURNED_QC',
    unresolvedConflicts: 1,
    version: 2,
    qcRevisionNotice: true,
  },
]

describe('quality board filters', () => {
  it('filters by status, keyword and unresolved conflicts', () => {
    expect(filterQcRows(rows, { status: 'ARCHIVED', keyword: '', onlyConflicts: false }).map((row) => row.recordId)).toEqual(['R2'])
    expect(filterQcRows(rows, { status: '', keyword: '入院', onlyConflicts: false }).map((row) => row.recordId)).toEqual(['R1'])
    expect(filterQcRows(rows, { status: '', keyword: '', onlyConflicts: true }).map((row) => row.recordId)).toEqual(['R1', 'R3'])
  })

  it('summarizes the five quality indicators from the full row set', () => {
    expect(qcKpis(rows)).toEqual({
      total: 3,
      pendingSign: 1,
      returned: 1,
      unresolved: 3,
      archived: 1,
    })
    const filtered = filterQcRows(rows, { status: 'ARCHIVED', keyword: '', onlyConflicts: false })
    expect(filtered).toHaveLength(1)
    expect(qcKpis(rows).total).toBe(3)
    expect(qcKpis(filtered).total).toBe(1)
    expect(qcMatchLabel(filtered.length)).toBe('当前匹配 1 条')
    const source = readFileSync(new URL('../views/QualityControlView.vue', import.meta.url), 'utf8')
    expect(source).toContain('qcKpis(qc.rows.value)')
    expect(source).toContain('qcMatchLabel(visible.value.length)')
    expect(source).toContain('qcReturnBlockedReason')
  })

  it('keeps the return dialog open when the reason is blank', () => {
    expect(qcReturnBlockedReason('   ')).toBe('请填写退回原因')
    expect(qcReturnBlockedReason('诊断依据不足')).toBe('')
  })
})

function task(overrides: Partial<GenerationTask> = {}): GenerationTask {
  return {
    generationId: 'g1',
    generationNo: 'GN1',
    encounterId: 'E1',
    recordId: null,
    recordType: 'ADMISSION',
    status: 'RUNNING',
    progressStage: null,
    progressPercent: 10,
    resultVersionId: null,
    errorCode: null,
    errorMessage: null,
    modelName: null,
    tokenIn: 11,
    tokenOut: 22,
    durationMs: 30,
    startedAt: null,
    finishedAt: null,
    createdAt: '2026-12-21T00:00:00Z',
    ...overrides,
  }
}

function conflict(code = 50007): ApiError {
  return new ApiError({ code, message: '版本冲突', traceId: 'tr', timestamp: '2026-12-21T00:00:00Z' })
}

describe('generation cancel and intent reject', () => {
  it('cancels a running task with version 1 and a queued task with version 0', async () => {
    expect(cancelVersionOf({ status: 'RUNNING' })).toBe(1)
    expect(cancelVersionOf({ status: 'RUNNING', version: 4 })).toBe(4)
    expect(cancelVersionOf({ status: 'QUEUED' })).toBe(0)
    const cancelTask = vi.fn().mockResolvedValue(task({ status: 'CANCELLED', version: 2 }))
    const applied: GenerationTask[] = []
    let stopped = 0
    await runCancelGeneration('g1', {
      fetchTask: vi.fn().mockResolvedValue(task({ status: 'RUNNING' })),
      cancelTask,
      nextKey: () => 'key-running',
      resetKey: () => undefined,
      stillCurrent: () => true,
      applyTask: (next) => applied.push(next),
      fail: () => undefined,
      stopPoll: () => {
        stopped += 1
      },
    })
    expect(cancelTask).toHaveBeenCalledWith('g1', 1, 'key-running')
    expect(applied[0]?.status).toBe('CANCELLED')
    expect(stopped).toBe(1)

    const queuedCancel = vi.fn().mockResolvedValue(task({ status: 'CANCELLED' }))
    await runCancelGeneration('g1', {
      fetchTask: vi.fn().mockResolvedValue(task({ status: 'QUEUED', version: undefined })),
      cancelTask: queuedCancel,
      nextKey: () => 'key-queued',
      resetKey: () => undefined,
      stillCurrent: () => true,
      applyTask: () => undefined,
      fail: () => undefined,
      stopPoll: () => undefined,
    })
    expect(queuedCancel).toHaveBeenCalledWith('g1', 0, 'key-queued')
  })

  it('stops when the task is already terminal and retries once after 50007', async () => {
    const cancelTask = vi.fn()
    const applied: string[] = []
    await runCancelGeneration('g1', {
      fetchTask: vi.fn().mockResolvedValue(task({ status: 'SUCCEEDED', recordId: 'R1' })),
      cancelTask,
      nextKey: () => 'unused',
      resetKey: () => undefined,
      stillCurrent: () => true,
      applyTask: (next) => applied.push(next.status),
      fail: () => applied.push('fail'),
      stopPoll: () => applied.push('stop'),
    })
    expect(cancelTask).not.toHaveBeenCalled()
    expect(applied).toEqual(['SUCCEEDED', 'stop'])

    const bag = emptyWriteKey()
    const keys: string[] = []
    const retryCancel = vi.fn()
      .mockRejectedValueOnce(conflict())
      .mockResolvedValueOnce(task({ status: 'CANCELLED', version: 3 }))
    const retryFetch = vi.fn()
      .mockResolvedValueOnce(task({ status: 'RUNNING' }))
      .mockResolvedValueOnce(task({ status: 'RUNNING', version: 2 }))
    const messages: string[] = []
    await runCancelGeneration('g1', {
      fetchTask: retryFetch,
      cancelTask: retryCancel,
      nextKey: () => {
        const key = stableWriteKey(bag, { action: 'cancel', generationId: 'g1' })
        keys.push(key)
        return key
      },
      resetKey: () => resetWriteKey(bag),
      stillCurrent: () => true,
      applyTask: (next) => applied.push(next.status),
      fail: (message) => messages.push(message),
      stopPoll: () => undefined,
    })
    expect(retryCancel).toHaveBeenNthCalledWith(1, 'g1', 1, keys[0])
    expect(retryCancel).toHaveBeenNthCalledWith(2, 'g1', 2, keys[1])
    expect(keys[0]).not.toBe(keys[1])
    expect(messages).toEqual([])
    expect(applied).toContain('CANCELLED')
  })

  it('refreshes a terminal task after 50007 and fails if a second retry is still running', async () => {
    const terminalCancel = vi.fn().mockRejectedValueOnce(conflict(409))
    const seen: string[] = []
    await runCancelGeneration('g1', {
      fetchTask: vi.fn()
        .mockResolvedValueOnce(task({ status: 'RUNNING', version: 1 }))
        .mockResolvedValueOnce(task({ status: 'SUCCEEDED' })),
      cancelTask: terminalCancel,
      nextKey: () => 'once',
      resetKey: () => undefined,
      stillCurrent: () => true,
      applyTask: (next) => seen.push(next.status),
      fail: (message) => seen.push(message),
      stopPoll: () => seen.push('stop'),
    })
    expect(terminalCancel).toHaveBeenCalledTimes(1)
    expect(seen).toEqual(['SUCCEEDED', 'stop'])

    const messages: string[] = []
    const secondCancel = vi.fn().mockRejectedValue(conflict())
    await runCancelGeneration('g1', {
      fetchTask: vi.fn()
        .mockResolvedValueOnce(task({ status: 'RUNNING' }))
        .mockResolvedValueOnce(task({ status: 'RUNNING', version: 2 }))
        .mockResolvedValueOnce(task({ status: 'RUNNING', version: 3 })),
      cancelTask: secondCancel,
      nextKey: () => 'retry-key',
      resetKey: () => undefined,
      stillCurrent: () => true,
      applyTask: () => undefined,
      fail: (message) => messages.push(message),
      stopPoll: () => undefined,
    })
    expect(secondCancel).toHaveBeenCalledTimes(2)
    expect(messages).toEqual(['生成任务版本已变化，取消未完成，请刷新后重试'])
  })

  it('drops a cancel result after unmount or a context switch', async () => {
    const applied: string[] = []
    await runCancelGeneration('g1', {
      fetchTask: vi.fn().mockResolvedValue(task({ status: 'CANCELLED' })),
      cancelTask: vi.fn(),
      nextKey: () => 'k',
      resetKey: () => undefined,
      stillCurrent: () => false,
      applyTask: () => applied.push('written'),
      fail: () => applied.push('failed'),
      stopPoll: () => applied.push('stopped'),
    })
    expect(applied).toEqual([])
    const scope = createAsyncScope()
    const token = nextAsyncToken(scope)
    disposeAsyncScope(scope)
    let written = false
    commitIfCurrent(scope, token, true, () => {
      written = true
    })
    expect(written).toBe(false)
  })

  it('sends G-07 with version and PARSED, and blocks outpatient encounter fallback', () => {
    expect(rejectIntentBody({ version: undefined }, '不采用')).toEqual({
      reason: '不采用',
      version: 0,
      expectedStatus: 'PARSED',
    })
    expect(rejectIntentBody({ version: 3 }, '不采用').version).toBe(3)
    expect(requireInpatientEncounterId('OUTPATIENT', 'E-LEAK')).toBeNull()
    expect(requireInpatientEncounterId('INPATIENT', '  ')).toBeNull()
    expect(requireInpatientEncounterId('INPATIENT', 'E1')).toBe('E1')
    expect(inpatientAiBlockMessage('OUTPATIENT', 'E-LEAK')).toContain('门诊病历')
    expect(inpatientAiBlockMessage('INPATIENT', '')).toBe('请先填写住院编号')
    expect(inpatientAiBlockMessage('INPATIENT', 'E1')).toBeNull()
    const source = readFileSync(new URL('../composables/useAiAssistant.ts', import.meta.url), 'utf8')
    expect(source).toContain('rejectIntentBody(intent, reason.trim())')
    expect(source).toContain('requireInpatientEncounterId(emr.category, emr.encounterId)')
    expect(source.includes('emr.current?.encounterId') || source.includes('emr.current.encounterId')).toBe(false)
  })

  it('captures ApiError text and a fallback for unknown failures', () => {
    const apiError = new ApiError({ code: 50004, message: '病历不存在', traceId: 'tr', timestamp: '2026-12-21T00:00:00Z' })
    expect(toErrorMessage(apiError, '加载失败')).toBe('病历不存在')
    expect(toErrorMessage('down', '加载失败')).toBe('加载失败')
  })
})
