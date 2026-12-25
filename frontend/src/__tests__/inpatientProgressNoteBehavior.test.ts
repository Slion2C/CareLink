import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { createPinia, setActivePinia } from 'pinia'
import * as consultationApi from '../api/consultations'
import * as aiApi from '../api/ai'
import type { ConsultationView } from '../api/consultations'
import type { GenerationTask } from '../api/ai'
import { useConsultations, validateConsultationForAi } from '../composables/useConsultations'

vi.mock('vue-router', () => ({
  useRoute: () => ({ query: {} }),
  useRouter: () => ({ push: vi.fn() }),
}))

function emptyForm() {
  return {
    chiefComplaint: '',
    presentIllness: '',
    pastHistory: '',
    physicalExam: '',
    initialDiagnosis: '',
    note: '',
  }
}

function consultationViewOf(overrides: Partial<ConsultationView> = {}): ConsultationView {
  return {
    consultationId: 'c-inpatient-1',
    consultationNo: 'C-1',
    emrCategory: 'INPATIENT',
    encounterId: 'enc-1',
    registrationId: null,
    patientId: '10001',
    doctorId: '3001',
    departmentId: '1001',
    status: 'DRAFT',
    emrRecordId: null,
    aiGenerationId: null,
    version: 1,
    chiefComplaint: '今日咳嗽较前加重',
    presentIllness: '活动后气促，夜间不能平卧',
    pastHistory: '',
    physicalExam: '',
    initialDiagnosis: '心功能不全待排',
    note: '',
    createdAt: '2026-12-23T00:00:00Z',
    updatedAt: '2026-12-23T00:00:00Z',
    ...overrides,
  }
}

function generationTaskOf(): GenerationTask {
  return {
    generationId: 'gen-1',
    generationNo: 'G1',
    encounterId: 'enc-1',
    recordId: null,
    recordType: 'WARD_ROUND',
    status: 'RUNNING',
    progressStage: 'CONTEXT',
    progressPercent: 10,
    resultVersionId: null,
    errorCode: null,
    errorMessage: null,
    modelName: 'stub',
    tokenIn: null,
    tokenOut: null,
    durationMs: null,
    startedAt: null,
    finishedAt: null,
    createdAt: '2026-12-23T00:00:00Z',
    consultationId: 'c-inpatient-1',
    emrCategory: 'INPATIENT',
    registrationId: null,
    version: 1,
  }
}

describe('Inpatient progress note behavior', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
  })

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('validates inpatient progress note fields without pastHistory and keeps outpatient four fields', () => {
    expect(validateConsultationForAi(emptyForm(), 'INPATIENT'))
      .toEqual(['病情变化', '病情变化经过', '目前诊断'])
    expect(validateConsultationForAi({
      ...emptyForm(),
      chiefComplaint: '今日咳嗽较前加重',
      presentIllness: '活动后气促',
      pastHistory: '',
      initialDiagnosis: '心功能不全待排',
    }, 'INPATIENT')).toEqual([])
    expect(validateConsultationForAi({
      ...emptyForm(),
      chiefComplaint: '今日咳嗽较前加重',
      presentIllness: ' ',
      pastHistory: '',
      initialDiagnosis: '心功能不全待排',
    }, 'INPATIENT')).toEqual(['病情变化经过'])
    expect(validateConsultationForAi({
      ...emptyForm(),
      chiefComplaint: '今日咳嗽较前加重',
      presentIllness: '活动后气促',
      pastHistory: '',
      initialDiagnosis: '',
    }, 'INPATIENT')).toEqual(['目前诊断'])

    expect(validateConsultationForAi(emptyForm()))
      .toEqual(['主诉', '现病史', '既往史', '初步诊断'])
    expect(validateConsultationForAi(emptyForm(), 'OUTPATIENT'))
      .toEqual(['主诉', '现病史', '既往史', '初步诊断'])
    expect(validateConsultationForAi({
      ...emptyForm(),
      chiefComplaint: '胸闷2小时',
      presentIllness: '活动后加重',
      pastHistory: '',
      initialDiagnosis: '冠心病待查',
    })).toEqual(['既往史'])
  })

  it('saveAndGenerate gates inpatient by three fields and outpatient by four fields', async () => {
    const saveInpatientSpy = vi.spyOn(consultationApi, 'saveInpatientConsultation')
      .mockResolvedValue(consultationViewOf())
    const saveOutpatientSpy = vi.spyOn(consultationApi, 'saveOutpatientConsultation')
      .mockResolvedValue(consultationViewOf({
        consultationId: 'c-outpatient-1',
        emrCategory: 'OUTPATIENT',
        encounterId: null,
        registrationId: '60001',
      }))
    const generateSpy = vi.spyOn(aiApi, 'startConsultationGeneration')
      .mockResolvedValue(generationTaskOf())

    const station = useConsultations()
    station.category.value = 'INPATIENT'
    station.encounterId.value = 'enc-1'
    station.form.chiefComplaint = '今日咳嗽较前加重'
    station.form.presentIllness = '活动后气促，夜间不能平卧'
    station.form.pastHistory = ''
    station.form.initialDiagnosis = '心功能不全待排'

    await station.saveAndGenerate('TPL_INP_PROG', 'WARD_ROUND', '2026-12-23')
    expect(saveInpatientSpy).toHaveBeenCalledTimes(1)
    expect(generateSpy).toHaveBeenCalledTimes(1)
    expect(saveInpatientSpy.mock.calls[0][1]).toMatchObject({
      chiefComplaint: '今日咳嗽较前加重',
      presentIllness: '活动后气促，夜间不能平卧',
      pastHistory: '',
      initialDiagnosis: '心功能不全待排',
    })
    station.clearPoll()

    // 住院缺目前诊断：仅提示不发起保存/生成
    saveInpatientSpy.mockClear()
    generateSpy.mockClear()
    station.form.initialDiagnosis = ''
    await station.saveAndGenerate('TPL_INP_PROG', 'WARD_ROUND', '2026-12-23')
    expect(saveInpatientSpy).not.toHaveBeenCalled()
    expect(generateSpy).not.toHaveBeenCalled()

    // 门诊缺既往史仍被拦截
    station.category.value = 'OUTPATIENT'
    station.registrationId.value = '60001'
    station.form.chiefComplaint = '胸闷2小时'
    station.form.presentIllness = '活动后加重'
    station.form.pastHistory = ''
    station.form.initialDiagnosis = '冠心病待查'
    await station.saveAndGenerate('TPL_OUT_1', 'OUTPATIENT_INITIAL', '2026-12-23')
    expect(saveOutpatientSpy).not.toHaveBeenCalled()
    expect(generateSpy).not.toHaveBeenCalled()

    // 门诊补齐既往史后可保存并生成
    station.form.pastHistory = '无'
    await station.saveAndGenerate('TPL_OUT_1', 'OUTPATIENT_INITIAL', '2026-12-23')
    expect(saveOutpatientSpy).toHaveBeenCalledTimes(1)
    expect(generateSpy).toHaveBeenCalledTimes(1)
    station.clearPoll()
  })

  it('ConsultationView renders track-aware progress note labels, hides past history in inpatient and skips auto extraction', () => {
    const view = readFileSync(resolve(__dirname, '../views/ConsultationView.vue'), 'utf8')
    const composable = readFileSync(resolve(__dirname, '../composables/useConsultations.ts'), 'utf8')

    expect(view).toContain('病情变化')
    expect(view).toContain('病情变化经过')
    expect(view).toContain('目前诊断')
    expect(view).toContain('处理计划与查房意见')
    expect(view).toContain('生命体征与体格检查')
    expect(view).toContain('住院病程 · 病情变化记录')
    expect(view).toContain("page.category.value === 'INPATIENT' ? '病情变化' : '主诉'")
    expect(view).toContain("page.category.value === 'INPATIENT' ? '病情变化经过' : '现病史'")
    expect(view).toContain("page.category.value === 'INPATIENT' ? '目前诊断' : '初步诊断'")
    expect(view).toContain("page.category.value === 'INPATIENT' ? '处理计划与查房意见' : '问诊备注'")
    expect(view).toContain("v-if=\"page.category.value !== 'INPATIENT'\"")
    expect(view).toContain('既往史')
    expect(view).toContain('现病史')
    expect(view).toContain('validateConsultationForAi(page.form, page.category.value)')
    expect(composable).toContain('validateConsultationForAi(form, category.value)')
    expect(view).toMatch(/category\.value !== 'INPATIENT'[\s\S]{0,160}extractPastHistory/)

    // 既有左右分栏、历史记录、表单、生成与完整病历能力保留
    expect(view).toContain('consultation-split')
    expect(view).toContain('history-pane')
    expect(view).toContain('current-pane')
    expect(view).toContain('loadHistoryTimeline')
    expect(view).toContain('结构化问诊记录')
    expect(view).toContain('PhysicalExamEditor')
    expect(view).toContain('保存问诊草稿')
    expect(view).toContain('保存并生成 AI 病历')
    expect(view).not.toContain('get_emr_history')
    expect(view).not.toContain('调用编号')
    expect(view).toContain('查看完整病历')
    expect(view).toContain('EmrFullRecordDrawer')
    expect(view).not.toContain('AI 调取历史病历填写')
    expect(view).not.toContain("from '@/api")
  })
})
