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

/**
 * AGY 医生问病「左栏上次及既往记录 / 右栏本次问诊」病情对比分栏契约测试
 * （严禁编码实现方删改断言）。
 */

function toolResult(result: Record<string, unknown>, toolCallId = '991101'): ToolExecutionResult {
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

describe('Consultation History Split Pane Contract', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('normalizeConsultationHistory sorts newest first, maps sources/items and deduplicates safely', () => {
    const fromSources = normalizeConsultationHistory({
      sources: [
        {
          recordId: '101',
          recordDate: '2024-03-18',
          recordType: 'OUTPATIENT_FOLLOWUP',
          title: '2024 复诊病历',
          status: 'SIGNED',
          excerpt: '血压控制尚可，偶有头晕',
        },
        {
          recordId: '102',
          recordDate: '2026-08-15',
          recordType: 'OUTPATIENT_FOLLOWUP',
          title: '2026 复诊病历',
          status: 'SIGNED',
          excerpt: '近期活动后胸闷，血压偏高',
          visitOrder: 2,
          recencyRank: 1,
        },
      ],
      items: [
        { recordId: '102', recordDate: '2026-08-15', summary: '重复项应去重' },
      ],
    })
    expect(fromSources.map((row) => row.recordId)).toEqual(['102', '101'])
    expect(fromSources[0]).toMatchObject({
      recordId: '102',
      recordDate: '2026-08-15',
      title: '2026 复诊病历',
      status: 'SIGNED',
      summary: '近期活动后胸闷，血压偏高',
    })
    expect(fromSources[1].summary).toBe('血压控制尚可，偶有头晕')

    const fromItems = normalizeConsultationHistory({
      items: [
        {
          recordId: '201',
          recordDate: '2025-05-10',
          recordType: 'OUTPATIENT_INITIAL',
          status: 'SIGNED',
          summary: '上次问诊：咳嗽咳痰好转',
        },
      ],
    })
    expect(fromItems).toHaveLength(1)
    expect(fromItems[0]).toMatchObject({
      recordId: '201',
      recordDate: '2025-05-10',
      recordType: 'OUTPATIENT_INITIAL',
      status: 'SIGNED',
      summary: '上次问诊：咳嗽咳痰好转',
    })
    expect(fromItems[0].title).toBeTruthy()

    expect(normalizeConsultationHistory(null)).toEqual([])
    expect(normalizeConsultationHistory({})).toEqual([])
    expect(normalizeConsultationHistory({ items: 'bad', sources: [{ recordId: ' ' }] })).toEqual([])
  })

  it('useConsultations.loadHistoryTimeline reads history without synthesizing pastHistory and supports selection/error', async () => {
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
    expect(station.historyRecords.value).toEqual([])
    expect(station.historyLoading.value).toBe(false)
    expect(station.historyError.value).toBe('')
    expect(typeof station.loadHistoryTimeline).toBe('function')
    expect(typeof station.selectHistoryRecord).toBe('function')

    station.category.value = 'OUTPATIENT'
    station.registrationId.value = '60001'
    await station.loadHistoryTimeline()

    expect(spy).toHaveBeenCalled()
    const [body, key] = spy.mock.calls[0]
    expect(body.args?.synthesizePastHistory).toBe('false')
    expect(body.args?.registrationId).toBe('60001')
    expect(typeof key).toBe('string')
    expect(key.length).toBeGreaterThan(0)
    expect(station.form.pastHistory).toBe('')
    expect(station.historyLoading.value).toBe(false)
    expect(station.historyError.value).toBe('')
    expect(station.historyRecords.value.map((row) => row.recordId)).toEqual(['301', '302'])
    expect(station.selectedHistoryRecordId.value).toBe('301')

    station.selectHistoryRecord('302')
    expect(station.selectedHistoryRecordId.value).toBe('302')

    // 住院轨道请求体携带 encounterId
    spy.mockClear()
    station.category.value = 'INPATIENT'
    station.encounterId.value = 'enc-9001'
    await station.loadHistoryTimeline()
    const [inpatientBody] = spy.mock.calls[0]
    expect(inpatientBody.encounterId).toBe('enc-9001')
    expect(inpatientBody.args?.encounterId).toBe('enc-9001')
    expect(inpatientBody.args?.synthesizePastHistory).toBe('false')

    // 失败时记录错误且不抛异常、不污染本次问诊表单
    spy.mockRejectedValueOnce(new Error('历史记录服务暂不可用'))
    await expect(station.loadHistoryTimeline()).resolves.toBeUndefined()
    expect(station.historyError.value).toContain('历史记录服务暂不可用')
    expect(station.historyLoading.value).toBe(false)
    expect(station.form.pastHistory).toBe('')
  })

  it('ConsultationView splits into previous-history left pane and current-consultation right pane', () => {
    const view = readFileSync(resolve(__dirname, '../views/ConsultationView.vue'), 'utf8')

    // 左右分栏骨架与左右内容语义
    expect(view).toContain('consultation-split')
    expect(view).toContain('history-pane')
    expect(view).toContain('current-pane')
    expect(view).toContain('本次问诊')
    expect(view).toContain('上一次')
    expect(view).toContain('更早记录')
    expect(view).toContain('病情变化')
    expect(view.indexOf('history-pane')).toBeLessThan(view.indexOf('current-pane'))

    // 左栏数据/交互：加载历史、选中记录、打开完整病历
    expect(view).toContain('loadHistoryTimeline')
    expect(view).toContain('historyRecords')
    expect(view).toContain('historyLoading')
    expect(view).toContain('historyError')
    expect(view).toContain('selectedHistoryRecord')
    expect(view).toContain('selectHistoryRecord')
    expect(view).toContain('openFullRecord')
    expect(view).toContain('查看完整病历')

    // 右栏保留既有本次问诊表单、模板、保存与生成能力
    expect(view).toContain('结构化问诊记录')
    expect(view).toContain('page.form.chiefComplaint')
    expect(view).toContain('page.form.presentIllness')
    expect(view).toContain('page.form.initialDiagnosis')
    expect(view).toContain('PhysicalExamEditor')
    expect(view).toContain('保存问诊草稿')
    expect(view).toContain('保存并生成 AI 病历')
    expect(view).toContain('v-if="!page.lockedTrack.value"')
    expect(view).not.toContain('get_emr_history')
    expect(view).not.toContain('调用编号')
    expect(view).not.toContain('AI 调取历史病历填写')

    // 响应式折叠与安全红线
    expect(view).toMatch(/@media\s*\(max-width:[^)]+\)/)
    expect(view).not.toContain('storageUri')
    expect(view).not.toContain('storage_uri')
    expect(view).not.toContain("baseURL: ''")
    expect(view.includes("from '@/api") || view.includes('from "@/api')).toBe(false)
  })
})
