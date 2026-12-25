import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createSSRApp, defineComponent, h, type App } from 'vue'
import { renderToString } from 'vue/server-renderer'
import * as aiApi from '../api/ai'
import type { ToolExecutionResult } from '../api/ai'
import { useConsultations, type PastHistoryTrace } from '../composables/useConsultations'
import { useAuthStore } from '../stores/auth'
import OutpatientConsultationSection from '../components/outpatient/OutpatientConsultationSection.vue'

vi.mock('vue-router', () => ({
  useRoute: () => ({ query: {} }),
  useRouter: () => ({ push: vi.fn() }),
}))

function deferred<T>() {
  let resolve: (value: T) => void = () => undefined
  let reject: (reason?: unknown) => void = () => undefined
  const promise = new Promise<T>((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
}

function toolResult(result: Record<string, unknown>, toolCallId = '991001'): ToolExecutionResult {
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
      synthesisMode: 'AI_FUNCTION_CALLING',
      modelVersion: 'gpt-clinical-v1',
      degradedReason: null,
      suggestedPastHistory: '既往高血压3级5年；无已知药物及食物过敏史。',
      sources: [],
      warnings: [],
      items: [],
      ...result,
    },
  }
}

function registerElementStubs(app: App) {
  app.component('ElButton', defineComponent({
    name: 'ElButton',
    inheritAttrs: false,
    setup(_, { attrs, slots }) {
      return () => h('button', { ...attrs, type: 'button' }, slots.default?.())
    },
  }))
  app.component('ElAlert', defineComponent({
    name: 'ElAlert',
    inheritAttrs: false,
    setup(_, { attrs }) {
      return () => h('div', { 'data-alert': attrs.type ?? '' }, typeof attrs.title === 'string' ? attrs.title : '')
    },
  }))
  app.component('ElSelect', defineComponent({
    name: 'ElSelect',
    inheritAttrs: false,
    setup(_, { slots }) {
      return () => h('div', slots.default?.())
    },
  }))
  app.component('ElOption', defineComponent({
    name: 'ElOption',
    inheritAttrs: false,
    setup() {
      return () => null
    },
  }))
}

async function renderConsultationSection(station: ReturnType<typeof useConsultations>, pinia: ReturnType<typeof createPinia>) {
  const app = createSSRApp(defineComponent({
    setup() {
      return () => h(OutpatientConsultationSection, {
        station,
        registrationId: '60001',
        patientId: '10001',
      })
    },
  }))
  app.config.warnHandler = () => undefined
  app.use(pinia)
  registerElementStubs(app)
  return renderToString(app)
}

describe('Past History AI Function Calling Behavior', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
  })

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('drops stale extraction response after switching registration and resets extracting state', async () => {
    const pending = deferred<ToolExecutionResult>()
    vi.spyOn(aiApi, 'executeEmrHistoryTool').mockImplementation(() => pending.promise)
    const station = useConsultations()
    station.category.value = 'OUTPATIENT'
    station.registrationId.value = '60001'
    station.form.pastHistory = ''

    const extraction = station.extractPastHistory({ patientId: '10001' })
    expect(station.extractingPastHistory.value).toBe(true)

    station.registrationId.value = '60002'
    expect(station.extractingPastHistory.value).toBe(false)
    expect(station.pastHistoryTrace.value).toBeNull()
    station.form.pastHistory = '新患者医生手填既往史'

    pending.resolve(toolResult({ suggestedPastHistory: '旧患者高血压既往史' }))
    const result = await extraction
    expect(result).toBeNull()
    expect(station.form.pastHistory).toBe('新患者医生手填既往史')
    expect(station.extractingPastHistory.value).toBe(false)
    station.clearPoll()
  })

  it('does not overwrite or invent past history when no records exist and allergy is UNKNOWN', async () => {
    vi.spyOn(aiApi, 'executeEmrHistoryTool').mockResolvedValue(toolResult({
      patientId: '10002',
      allergyStatus: 'UNKNOWN',
      synthesisMode: 'FALLBACK_EXTRACTION',
      modelVersion: null,
      degradedReason: '未检出已签名历史病历且过敏史未核实，未生成既往史事实',
      suggestedPastHistory: '',
      sources: [],
      warnings: ['未检出已签名历史病历；过敏史尚未核实，请现场询问补充'],
    }, '992001'))
    const station = useConsultations()
    station.category.value = 'OUTPATIENT'
    station.registrationId.value = '60002'
    station.form.pastHistory = ''

    await station.extractPastHistory({ patientId: '10002' })
    expect(station.form.pastHistory).toBe('')
    expect(station.pastHistoryTrace.value?.appliedMode).toBe('EMPTY')
    expect(station.pastHistoryTrace.value?.suggestedPastHistory).toBe('')
    expect(station.pastHistoryTrace.value?.warnings.join('；')).toContain('未检出已签名历史病历')
    expect(station.pastHistoryTrace.value?.warnings.join('；')).not.toContain('无过敏')
    expect(station.pastHistoryTrace.value?.warnings.join('；')).not.toContain('平素体健')

    // 已有医生手填内容时不覆盖
    station.form.pastHistory = '医生手填：慢性胃炎'
    await station.extractPastHistory({ patientId: '10002' })
    expect(station.form.pastHistory).toBe('医生手填：慢性胃炎')
    expect(station.pastHistoryTrace.value?.appliedMode).toBe('EMPTY')
    station.clearPoll()
  })

  it('sends encounterId for inpatient track and keeps top-level/args context in sync', async () => {
    const spy = vi.spyOn(aiApi, 'executeEmrHistoryTool').mockResolvedValue(toolResult({}))
    const station = useConsultations()
    station.category.value = 'INPATIENT'
    station.encounterId.value = '10086'

    await station.extractPastHistory({ patientId: '10001' })

    expect(spy).toHaveBeenCalledTimes(1)
    const [body, idempotencyKey] = spy.mock.calls[0] ?? []
    expect(body).toEqual({
      encounterId: '10086',
      args: {
        patientId: '10001',
        encounterId: '10086',
        synthesizePastHistory: 'true',
      },
    })
    expect(idempotencyKey).toBeTruthy()
    expect(station.pastHistoryTrace.value?.toolName).toBe('get_emr_history')
    station.clearPoll()
  })

  it('renders auto past-history timeline trace card and lazy full-record trigger via SSR', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-op',
      workspace: 'OUTPATIENT',
    })
    const station = useConsultations()
    station.category.value = 'OUTPATIENT'
    station.registrationId.value = '60001'
    station.form.pastHistory = '医生手填：偶发偏头痛'
    const baseTrace: PastHistoryTrace = {
      toolName: 'get_emr_history',
      toolCallId: '991001',
      synthesisMode: 'AI_FUNCTION_CALLING',
      modelVersion: 'gpt-clinical-v1',
      degradedReason: null,
      suggestedPastHistory: '既往高血压3级5年；2021年腹腔镜阑尾切除术。',
      sources: [
        {
          recordId: '7001',
          recordType: 'OUTPATIENT_FOLLOWUP',
          recordDate: '2026-08-15',
          title: '门诊复诊病历',
          status: 'SIGNED',
          excerpt: '既往高血压3级5年，2021年腹腔镜阑尾切除术',
          visitOrder: 4,
          recencyRank: 1,
          detailTier: 'DETAILED',
        },
      ],
      warnings: ['过敏项「头孢克洛」为待核实状态，待医生现场核实'],
      allergyStatus: 'HAS_ALLERGY',
      appliedMode: 'PREVIEW',
      previousPastHistory: '医生手填：偶发偏头痛',
    }
    station.pastHistoryTrace.value = baseTrace

    const previewHtml = await renderConsultationSection(station, pinia)
    expect(previewHtml).not.toContain('AI 调取历史病历填写')
    expect(previewHtml).toContain('past-history-box')
    expect(previewHtml).toContain('查看完整病历')
    expect(previewHtml).not.toContain('get_emr_history')
    expect(previewHtml).not.toContain('调用编号')
    expect(previewHtml).not.toContain('991001')
    expect(previewHtml).toContain('AI Function Calling 总结')
    expect(previewHtml).toContain('门诊复诊病历')
    expect(previewHtml).toContain('最近·详')
    expect(previewHtml).toContain('头孢克洛')
    expect(previewHtml).toContain('追加到末尾')
    expect(previewHtml).toContain('替换原内容')
    expect(previewHtml).toContain('建议：既往高血压3级5年；2021年腹腔镜阑尾切除术。')
    expect(previewHtml).not.toContain('既往高血压3级5年，2021年腹腔镜阑尾切除术')

    station.pastHistoryTrace.value = {
      ...baseTrace,
      synthesisMode: 'FALLBACK_EXTRACTION',
      appliedMode: 'AUTO',
    }
    const autoHtml = await renderConsultationSection(station, pinia)
    expect(autoHtml).toContain('规则提取（本地降级）')
    expect(autoHtml).toContain('撤销填入')
    expect(autoHtml).not.toContain('get_emr_history')
    expect(autoHtml).not.toContain('调用编号')
    expect(autoHtml).not.toContain('991001')
    expect(autoHtml).toContain('最近·详')
    expect(autoHtml).toContain('查看完整病历')
    expect(autoHtml).toContain('头孢克洛')
    expect(autoHtml).not.toContain('建议填入：')
    expect(autoHtml).not.toContain('追加到末尾')
    expect(autoHtml).not.toContain('替换原内容')
    expect(autoHtml).not.toContain('既往高血压3级5年，2021年腹腔镜阑尾切除术')
    station.clearPoll()
  })
})
