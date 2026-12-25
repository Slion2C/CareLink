import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { createPinia, setActivePinia } from 'pinia'
import * as aiApi from '../api/ai'
import type { ToolExecutionResult } from '../api/ai'
import { normalizeConsultationHistory } from '../components/consultation/consultationHistory'
import { useConsultations } from '../composables/useConsultations'

vi.mock('vue-router', () => ({
  useRoute: () => ({ query: {} }),
  useRouter: () => ({ push: vi.fn() }),
}))

function toolResult(result: Record<string, unknown>, toolCallId = '991201'): ToolExecutionResult {
  return {
    toolName: 'get_emr_history',
    status: 'SUCCEEDED',
    requiresConfirmation: false,
    confirmationId: null,
    toolCallId,
    message: '已完成',
    result: {
      patientId: '10001',
      allergyStatus: 'NONE_KNOWN',
      synthesisMode: 'FALLBACK_EXTRACTION',
      modelVersion: null,
      degradedReason: null,
      suggestedPastHistory: '',
      sources: [],
      warnings: [],
      items: [],
      ...result,
    },
  }
}

function deferred<T>() {
  let resolveRaw: (value: T | PromiseLike<T>) => void = () => undefined
  let rejectRaw: (reason?: unknown) => void = () => undefined
  const promise = new Promise<T>((done, fail) => {
    resolveRaw = done
    rejectRaw = fail
  })
  return {
    promise,
    resolve: (value?: T | PromiseLike<T>) => resolveRaw(value as T),
    reject: (reason?: unknown) => rejectRaw(reason),
  }
}

describe('Consultation history timeline behavior', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
  })

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('normalizes sources/items, deduplicates, sorts by date desc and handles malformed input safely', () => {
    const result = normalizeConsultationHistory({
      sources: [
        {
          recordId: ' r-old ',
          recordDate: ' 2024-03-18 ',
          recordType: 'OUTPATIENT_FOLLOWUP',
          title: '   ',
          status: ' SIGNED ',
          excerpt: '  较早摘要  ',
          recencyRank: 2,
        },
        {
          recordId: 'r-new',
          recordDate: '2026-08-15',
          recordType: null,
          title: null,
          status: null,
          summary: '  较新摘要  ',
          recencyRank: 1,
        },
        {
          recordId: 'r-old',
          recordDate: '2020-01-01',
          excerpt: '重复项应保留首次',
        },
        {
          recordId: 'r-no-date',
          recordDate: null,
          summary: '无日期记录',
        },
        {
          recordId: 'r-same-date-a',
          recordDate: '2026-08-15',
          recencyRank: 2,
          summary: '同日 rank 2',
        },
        {
          recordId: 'r-same-date-b',
          recordDate: '2026-08-15',
          recencyRank: 1,
          summary: '同日 rank 1',
        },
        { recordId: '   ' },
        null,
      ],
      items: [{ recordId: 'r-new', summary: 'items 不应覆盖 sources' }],
    })

    expect(result.map((row) => row.recordId)).toEqual([
      'r-new',
      'r-same-date-b',
      'r-same-date-a',
      'r-old',
      'r-no-date',
    ])
    expect(result[0]).toMatchObject({
      recordId: 'r-new',
      recordDate: '2026-08-15',
      recordType: null,
      title: '历史病历',
      status: null,
      summary: '较新摘要',
      recencyRank: 1,
    })
    expect(result.find((row) => row.recordId === 'r-old')).toMatchObject({
      recordDate: '2024-03-18',
      recordType: 'OUTPATIENT_FOLLOWUP',
      title: 'OUTPATIENT_FOLLOWUP',
      status: 'SIGNED',
      summary: '较早摘要',
      recencyRank: 2,
    })

    const itemsOnly = normalizeConsultationHistory({
      items: [
        {
          recordId: '201',
          recordDate: '2025-05-10',
          recordType: 'OUTPATIENT_INITIAL',
          title: '初诊记录',
          status: 'SIGNED',
          summary: '上次问诊：咳嗽好转',
        },
      ],
    })
    expect(itemsOnly).toHaveLength(1)
    expect(itemsOnly[0]).toMatchObject({
      recordId: '201',
      title: '初诊记录',
      recordType: 'OUTPATIENT_INITIAL',
      status: 'SIGNED',
      summary: '上次问诊：咳嗽好转',
    })

    expect(normalizeConsultationHistory(null)).toEqual([])
    expect(normalizeConsultationHistory('bad')).toEqual([])
    expect(normalizeConsultationHistory([])).toEqual([])
    expect(normalizeConsultationHistory({ items: 'bad', sources: [{ recordId: ' ' }] })).toEqual([])
    expect(normalizeConsultationHistory({ sources: [], items: [{ recordId: '  ' }] })).toEqual([])
  })

  it('loads history timeline without synthesizing past history and supports selection and failure state', async () => {
    const spy = vi.spyOn(aiApi, 'executeEmrHistoryTool').mockResolvedValue(toolResult({
      items: [
        {
          recordId: '301',
          recordDate: '2026-08-15',
          recordType: 'OUTPATIENT_FOLLOWUP',
          status: 'SIGNED',
          summary: '上一次：活动后胸闷，血压 150/90',
        },
        {
          recordId: '302',
          recordDate: '2024-03-18',
          recordType: 'OUTPATIENT_FOLLOWUP',
          status: 'SIGNED',
          summary: '更早：血压控制尚可',
        },
      ],
    }))

    const station = useConsultations()
    station.category.value = 'OUTPATIENT'
    station.registrationId.value = '60001'
    station.form.pastHistory = ''
    station.pastHistoryTrace.value = null

    await station.loadHistoryTimeline()

    expect(spy).toHaveBeenCalledTimes(1)
    const [outpatientBody, key] = spy.mock.calls[0]
    expect(outpatientBody.args?.registrationId).toBe('60001')
    expect(outpatientBody.args?.synthesizePastHistory).toBe('false')
    expect(outpatientBody.encounterId).toBeUndefined()
    expect(typeof key).toBe('string')
    expect(key.length).toBeGreaterThan(0)
    expect(station.historyLoading.value).toBe(false)
    expect(station.historyError.value).toBe('')
    expect(station.historyRecords.value.map((row) => row.recordId)).toEqual(['301', '302'])
    expect(station.selectedHistoryRecordId.value).toBe('301')
    expect(station.form.pastHistory).toBe('')
    expect(station.pastHistoryTrace.value).toBeNull()

    station.selectHistoryRecord('302')
    expect(station.selectedHistoryRecordId.value).toBe('302')
    station.selectHistoryRecord('missing')
    expect(station.selectedHistoryRecordId.value).toBe('302')

    // 重载后已有有效选中项保持选中
    await station.loadHistoryTimeline()
    expect(station.selectedHistoryRecordId.value).toBe('302')

    // 住院轨道：顶层与 args 均携带 encounterId 且 synthesizePastHistory='false'
    spy.mockClear()
    station.category.value = 'INPATIENT'
    station.encounterId.value = 'enc-9001'
    await station.loadHistoryTimeline()
    const [inpatientBody] = spy.mock.calls[0]
    expect(inpatientBody).toEqual({
      encounterId: 'enc-9001',
      args: {
        encounterId: 'enc-9001',
        synthesizePastHistory: 'false',
      },
    })

    // 失败：记录 historyError，不抛出、不改表单/既往史 trace
    station.form.pastHistory = '医生手填既往史'
    spy.mockRejectedValueOnce(new Error('历史记录服务暂不可用'))
    await expect(station.loadHistoryTimeline()).resolves.toBeUndefined()
    expect(station.historyError.value).toContain('历史记录服务暂不可用')
    expect(station.historyLoading.value).toBe(false)
    expect(station.form.pastHistory).toBe('医生手填既往史')
    expect(station.pastHistoryTrace.value).toBeNull()

    // 无上下文 id 时清空历史状态且不发起请求
    spy.mockClear()
    station.encounterId.value = '   '
    await station.loadHistoryTimeline()
    expect(spy).not.toHaveBeenCalled()
    expect(station.historyRecords.value).toEqual([])
    expect(station.selectedHistoryRecordId.value).toBe('')
    expect(station.historyError.value).toBe('')
    expect(station.historyLoading.value).toBe(false)
  })

  it('drops stale history responses on context switch, rapid refresh and resetDraft clears history state', async () => {
    const oldGate = deferred<ToolExecutionResult>()
    const newGate = deferred<ToolExecutionResult>()
    const spy = vi.spyOn(aiApi, 'executeEmrHistoryTool')
      .mockImplementationOnce(() => oldGate.promise)
      .mockImplementationOnce(() => newGate.promise)

    const station = useConsultations()
    station.category.value = 'OUTPATIENT'
    station.registrationId.value = '60001'

    const oldLoad = station.loadHistoryTimeline()
    expect(station.historyLoading.value).toBe(true)
    await vi.waitFor(() => expect(spy).toHaveBeenCalledTimes(1))

    // 切换挂号单：同步清空并使旧请求失效
    station.registrationId.value = '60002'
    expect(station.historyRecords.value).toEqual([])
    expect(station.selectedHistoryRecordId.value).toBe('')
    expect(station.historyLoading.value).toBe(false)

    const newLoad = station.loadHistoryTimeline()
    expect(station.historyLoading.value).toBe(true)
    await vi.waitFor(() => expect(spy).toHaveBeenCalledTimes(2))
    newGate.resolve(toolResult({
      items: [{ recordId: 'new-1', recordDate: '2026-12-22', summary: '新患者历史' }],
    }, '992002'))
    await newLoad
    expect(station.historyRecords.value.map((row) => row.recordId)).toEqual(['new-1'])
    expect(station.selectedHistoryRecordId.value).toBe('new-1')
    expect(station.historyLoading.value).toBe(false)

    // 旧请求迟到不得覆盖新结果或复活 loading
    oldGate.resolve(toolResult({
      items: [{ recordId: 'old-1', recordDate: '2020-01-01', summary: '旧患者历史' }],
    }, '992001'))
    await oldLoad
    expect(station.historyRecords.value.map((row) => row.recordId)).toEqual(['new-1'])
    expect(station.selectedHistoryRecordId.value).toBe('new-1')
    expect(station.historyLoading.value).toBe(false)

    // 同一上下文快速重复加载：先发出的迟到响应不得覆盖后发出的结果
    const firstGate = deferred<ToolExecutionResult>()
    const secondGate = deferred<ToolExecutionResult>()
    spy.mockReset()
    spy.mockImplementationOnce(() => firstGate.promise)
      .mockImplementationOnce(() => secondGate.promise)
    const first = station.loadHistoryTimeline()
    const second = station.loadHistoryTimeline()
    expect(station.historyLoading.value).toBe(true)
    secondGate.resolve(toolResult({
      items: [{ recordId: 'rapid-2', recordDate: '2026-12-23', summary: '后发结果' }],
    }))
    await second
    firstGate.resolve(toolResult({
      items: [{ recordId: 'rapid-1', recordDate: '2026-12-23', summary: '先发迟到结果' }],
    }))
    await first
    expect(station.historyRecords.value.map((row) => row.recordId)).toEqual(['rapid-2'])
    expect(station.selectedHistoryRecordId.value).toBe('rapid-2')
    expect(station.historyLoading.value).toBe(false)

    // resetDraft 同步清理历史状态
    station.historyError.value = '旧错误'
    station.resetDraft()
    expect(station.historyRecords.value).toEqual([])
    expect(station.selectedHistoryRecordId.value).toBe('')
    expect(station.historyError.value).toBe('')
    expect(station.historyLoading.value).toBe(false)
  })

  it('renders the two-pane history layout with previous record comparison and preserved consultation form', () => {
    const view = readFileSync(resolve(__dirname, '../views/ConsultationView.vue'), 'utf8')
    expect(view).toContain('consultation-split')
    expect(view).toContain('history-pane')
    expect(view).toContain('current-pane')
    expect(view.indexOf('history-pane')).toBeLessThan(view.indexOf('current-pane'))
    expect(view).toContain('既往记录 · 病情变化对照')
    expect(view).toContain('左：上一次及历史 · 右：本次问诊')
    expect(view).toContain('本次问诊')
    expect(view).toContain('loadHistoryTimeline')
    expect(view).toContain('selectHistoryRecord')
    expect(view).toContain('historyRecords')
    expect(view).toContain('historyLoading')
    expect(view).toContain('historyError')
    expect(view).toContain('selectedHistoryRecord')
    expect(view).toContain('查看完整病历')
    expect(view).toContain('更早记录')
    expect(view).toContain('暂未获取到既往记录')
    expect(view).toContain('结构化问诊记录')
    expect(view).toContain('PhysicalExamEditor')
    expect(view).toContain("v-if=\"!page.lockedTrack.value\"")
    expect(view).toContain('保存问诊草稿')
    expect(view).toContain('保存并生成 AI 病历')
    expect(view).not.toContain('get_emr_history')
    expect(view).not.toContain('调用编号')
    expect(view).not.toContain('AI 调取历史病历填写')
    expect(view).not.toContain("from '@/api")
    expect(view).toMatch(/@media\s*\(max-width:\s*960px\)/)
  })
})
