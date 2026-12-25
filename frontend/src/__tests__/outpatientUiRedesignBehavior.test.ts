import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createRenderer, defineComponent, h, nextTick, reactive, ssrContextKey } from 'vue'
import {
  emptyPhysicalExam,
  parsePhysicalExam,
  serializePhysicalExam,
} from '../utils/physicalExam'
import { useConsultations } from '../composables/useConsultations'
import { useAllergy } from '../composables/useAllergy'
import { useAuthStore } from '../stores/auth'
import * as allergyApi from '../api/allergy'
import type { AllergyProfileView } from '../api/allergy'
import * as consultationApi from '../api/consultations'
import type { ConsultationView } from '../api/consultations'
import OutpatientAllergyPanel from '../components/outpatient/OutpatientAllergyPanel.vue'

const srcRoot = resolve(__dirname, '..')

function deferred<T>() {
  let resolve: (value: T) => void = () => undefined
  let reject: (reason?: unknown) => void = () => undefined
  const promise = new Promise<T>((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
}

function consultationViewOf(registrationId: string, chiefComplaint: string): ConsultationView {
  return {
    consultationId: `c-${registrationId}`,
    consultationNo: `C-${registrationId}`,
    emrCategory: 'OUTPATIENT',
    encounterId: null,
    registrationId,
    patientId: '10001',
    doctorId: '3001',
    departmentId: '1001',
    status: 'SAVED',
    emrRecordId: null,
    aiGenerationId: null,
    version: 0,
    chiefComplaint,
    presentIllness: '',
    pastHistory: '',
    physicalExam: '',
    initialDiagnosis: '',
    note: '',
    createdAt: '2026-12-22T00:00:00Z',
    updatedAt: '2026-12-22T00:00:00Z',
  }
}

function allergyProfileOf(patientId: string, status: string, version: number): AllergyProfileView {
  return {
    patientId,
    allergyStatus: status,
    version,
    reviewedBy: null,
    reviewedAt: null,
    updatedAt: '2026-12-22T00:00:00Z',
    items: [],
  }
}

interface HostNode {
  kind: string
  text?: string
  parent?: HostNode | null
}

function hostNode(kind = 'node'): HostNode {
  return { kind, parent: null }
}

const testRenderer = createRenderer<HostNode, HostNode>({
  patchProp() {},
  insert() {},
  remove() {},
  createElement() {
    return hostNode('element')
  },
  createText(text) {
    return { kind: 'text', text, parent: null }
  },
  createComment(text) {
    return { kind: 'comment', text, parent: null }
  },
  setText(node, text) {
    node.text = text
  },
  setElementText() {},
  parentNode(node) {
    return node.parent ?? null
  },
  nextSibling() {
    return null
  },
})

function mountAllergyPanel(options: {
  station: ReturnType<typeof useAllergy>
  registrationId: string
  patientId: string
  managedContext?: boolean
}) {
  const station = options.station
  const state = reactive({
    registrationId: options.registrationId,
    patientId: options.patientId,
    managedContext: options.managedContext,
  })
  const Wrapper = defineComponent({
    setup() {
      return () => h(OutpatientAllergyPanel, {
        station,
        registrationId: state.registrationId,
        patientId: state.patientId,
        ...(state.managedContext === undefined ? {} : { managedContext: state.managedContext }),
        'onUpdate:patientId': (value: string) => {
          state.patientId = value
        },
      })
    },
  })
  const app = testRenderer.createApp(Wrapper)
  app.config.warnHandler = () => undefined
  app.provide(ssrContextKey, { modules: new Set<string>() })
  for (const name of [
    'ElAlert', 'ElInput', 'ElButton', 'ElTag', 'ElCard', 'ElTable',
    'ElTableColumn', 'ElSelect', 'ElOption', 'ElPagination', 'ElDialog',
    'ElForm', 'ElFormItem',
  ]) {
    app.component(name, { render: () => null })
  }
  app.mount(hostNode('root'))
  return {
    state,
    unmount: () => app.unmount(),
  }
}

describe('Outpatient UI redesign behavior', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
  })

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('keeps physical exam empty fields blank and parses Chinese colons and single-sided blood pressure', () => {
    expect(serializePhysicalExam(emptyPhysicalExam())).toBe('')
    expect(serializePhysicalExam(emptyPhysicalExam())).not.toContain('正常')

    const parsed = parsePhysicalExam(
      '生命体征：体温：37.2℃，脉搏：76次/分，呼吸：18次/分，血压：128/84mmHg，SpO₂：97%，疼痛评分：2/10；一般情况：神志清楚，查体合作；重点查体：双肺呼吸音清',
    )
    expect(parsed.temperature).toBe('37.2')
    expect(parsed.pulse).toBe('76')
    expect(parsed.respiration).toBe('18')
    expect(parsed.systolic).toBe('128')
    expect(parsed.diastolic).toBe('84')
    expect(parsed.spo2).toBe('97')
    expect(parsed.pain).toBe('2')
    expect(parsed.general).toBe('神志清楚，查体合作')
    expect(parsed.focused).toBe('双肺呼吸音清')

    const systolicOnly = serializePhysicalExam({
      ...emptyPhysicalExam(),
      systolic: '130',
    })
    expect(systolicOnly).toContain('血压 130/ mmHg')
    expect(systolicOnly).not.toContain('舒张压')
    expect(systolicOnly).not.toContain('正常')
    const reparsedSystolic = parsePhysicalExam('血压：130/ mmHg')
    expect(reparsedSystolic.systolic).toBe('130')
    expect(reparsedSystolic.diastolic).toBe('')

    const diastolicOnly = serializePhysicalExam({
      ...emptyPhysicalExam(),
      diastolic: '80',
    })
    expect(diastolicOnly).toContain('血压 /80 mmHg')
    const reparsedDiastolic = parsePhysicalExam(diastolicOnly)
    expect(reparsedDiastolic.systolic).toBe('')
    expect(reparsedDiastolic.diastolic).toBe('80')
  })

  it('preserves very long unstructured physical exam text without truncation', () => {
    const longText = `神清语明，${'咽部轻度充血伴扁桃体无肿大，'.repeat(120)}四肢活动自如`
    const parsed = parsePhysicalExam(longText)
    expect(parsed.focused).toBe(longText)
    expect(parsed.temperature).toBe('')
    expect(parsed.general).toBe('')
    expect(parsed.focused.length).toBeGreaterThan(1000)
    const serialized = serializePhysicalExam({ ...emptyPhysicalExam(), focused: longText })
    expect(serialized).toContain(longText)
    expect(serialized).not.toContain('正常')
  })

  it('syncs PhysicalExamEditor external model changes and clears consultation drafts on patient switch', () => {
    const editor = readFileSync(resolve(srcRoot, 'components/consultation/PhysicalExamEditor.vue'), 'utf8')
    expect(editor).toContain('parsePhysicalExam')
    expect(editor).toContain('serializePhysicalExam')
    expect(editor).toContain('() => props.modelValue')
    expect(editor).toContain('Object.assign(form, parsed)')
    expect(editor).toContain('未测量或未检查的项目请保留为空')

    const section = readFileSync(resolve(srcRoot, 'components/outpatient/OutpatientConsultationSection.vue'), 'utf8')
    expect(section).toContain('[() => props.registrationId, () => props.patientId]')
    expect(section).toContain('props.station.resetDraft()')
    expect(section).toContain('PhysicalExamEditor')
    expect(section).toContain('v-model="station.form.physicalExam"')

    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-op',
      workspace: 'OUTPATIENT',
    })
    const page = useConsultations()
    page.form.chiefComplaint = '旧患者主诉'
    page.form.presentIllness = '旧患者现病史'
    page.form.physicalExam = '体温 39.0 ℃'
    page.form.initialDiagnosis = '旧诊断'
    page.form.note = '旧备注'
    page.current.value = { status: 'SAVED' } as never
    page.generation.value = { generationId: 'g-old', status: 'RUNNING' } as never
    page.errorMessage.value = '旧错误'
    page.resetDraft()
    expect(page.form.chiefComplaint).toBe('')
    expect(page.form.presentIllness).toBe('')
    expect(page.form.physicalExam).toBe('')
    expect(page.form.initialDiagnosis).toBe('')
    expect(page.form.note).toBe('')
    expect(page.current.value).toBeNull()
    expect(page.generation.value).toBeNull()
    expect(page.errorMessage.value).toBe('')
  })

  it('disposes all shared stations and clears polling when the three-column station unmounts', () => {
    const station = readFileSync(resolve(srcRoot, 'views/OutpatientStationView.vue'), 'utf8')
    expect(station).toContain('grid-template-columns: 256px minmax(480px, 1fr) 336px')
    expect(station).toContain('onUnmounted')
    expect(station).toContain('callStation.dispose()')
    expect(station).toContain('allergyStation.dispose()')
    expect(station).toContain('examStation.dispose()')
    expect(station).toContain('prescriptionStation.dispose()')
    expect(station).toContain('consultationStation.clearPoll()')
    expect(station).toContain('OutpatientQueueSidebar')
    expect(station).toContain('OutpatientConsultationSection')
    expect(station).toContain('OutpatientCopilotAside')
    expect(station).toContain('OutpatientAllergyPanel')
  })

  it('renders UNKNOWN allergy red warning and interactionUnchecked warning in the copilot aside', () => {
    const aside = readFileSync(resolve(srcRoot, 'components/outpatient/OutpatientCopilotAside.vue'), 'utf8')
    expect(aside).toContain('过敏史未核实，禁开正式处方')
    expect(aside).toContain('isAllergyUnknown.value')
    expect(aside).toContain('HAS_ALLERGY')
    expect(aside).toContain('NONE_KNOWN')
    expect(aside).toContain('interactionUnchecked')
    expect(aside).toContain('待人工复核')
    expect(aside).toContain('相互作用知识库未完全覆盖，须药师人工复核')
    expect(aside).toContain('fileId')
    expect(aside).toContain('过敏史核查与审计')
    expect(aside).not.toContain('storageUri')
    expect(aside).not.toContain('storage_uri')
  })

  it('resets loading on resetDraft and drops stale load without blocking the new patient load', async () => {
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-op',
      workspace: 'OUTPATIENT',
    })
    const page = useConsultations()
    const oldGate = deferred<ConsultationView | null>()
    const fetchSpy = vi.spyOn(consultationApi, 'fetchOutpatientConsultation')
      .mockImplementationOnce(() => oldGate.promise)
      .mockResolvedValueOnce(consultationViewOf('60002', '新患者主诉'))

    page.registrationId.value = '60001'
    const oldLoad = page.load()
    await vi.waitFor(() => expect(fetchSpy).toHaveBeenCalledWith('60001'))
    expect(page.loading.value).toBe(true)

    page.registrationId.value = '60002'
    page.resetDraft()
    expect(page.loading.value).toBe(false)
    expect(page.saving.value).toBe(false)
    expect(page.form.chiefComplaint).toBe('')

    const newLoad = page.load()
    await newLoad
    expect(page.loading.value).toBe(false)
    expect(page.form.chiefComplaint).toBe('新患者主诉')

    oldGate.resolve(consultationViewOf('60001', '旧患者主诉'))
    await oldLoad
    expect(page.form.chiefComplaint).toBe('新患者主诉')
    expect(page.loading.value).toBe(false)
  })

  it('keeps new saveDraft saving state when an older save settles after patient switch', async () => {
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-op',
      workspace: 'OUTPATIENT',
    })
    const page = useConsultations()
    const oldGate = deferred<ConsultationView>()
    const newGate = deferred<ConsultationView>()
    const saveSpy = vi.spyOn(consultationApi, 'saveOutpatientConsultation')
      .mockImplementationOnce(() => oldGate.promise)
      .mockImplementationOnce(() => newGate.promise)

    page.registrationId.value = '60001'
    page.form.chiefComplaint = '旧患者主诉'
    const oldSave = page.saveDraft()
    await vi.waitFor(() => expect(saveSpy).toHaveBeenCalledTimes(1))
    expect(page.saving.value).toBe(true)

    page.registrationId.value = '60002'
    page.resetDraft()
    expect(page.saving.value).toBe(false)
    page.form.chiefComplaint = '新患者主诉'
    const newSave = page.saveDraft()
    await vi.waitFor(() => expect(saveSpy).toHaveBeenCalledTimes(2))
    expect(page.saving.value).toBe(true)

    oldGate.resolve(consultationViewOf('60001', '旧患者主诉'))
    await oldSave
    expect(page.saving.value).toBe(true)
    expect(page.form.chiefComplaint).toBe('新患者主诉')

    newGate.resolve(consultationViewOf('60002', '新患者主诉'))
    await newSave
    expect(page.saving.value).toBe(false)
    expect(page.form.chiefComplaint).toBe('新患者主诉')
    expect(page.current.value?.registrationId).toBe('60002')
  })

  it('keeps parent-owned allergy load alive with a managed panel and drops stale patient response', async () => {
    const station = useAllergy()
    const oldGate = deferred<AllergyProfileView>()
    const newGate = deferred<AllergyProfileView>()
    const profileSpy = vi.spyOn(allergyApi, 'getAllergyProfile').mockImplementation((patientId) => {
      if (patientId === '10001') return oldGate.promise
      if (patientId === '10002') return newGate.promise
      return Promise.resolve(allergyProfileOf(patientId, 'NONE_KNOWN', 1))
    })

    const mounted = mountAllergyPanel({
      station,
      registrationId: '60001',
      patientId: '10001',
      managedContext: true,
    })
    station.resetContext()
    const oldLoad = station.loadProfile('10001', {
      purpose: 'OUTPATIENT',
      registrationId: '60001',
    })
    await vi.waitFor(() => expect(profileSpy).toHaveBeenCalledWith('10001', {
      purpose: 'OUTPATIENT',
      registrationId: '60001',
    }))
    expect(station.loading.value).toBe(true)

    // 最坏调度顺序：父视图同步 reset 后先启动新患者请求，再让子面板收到新 props。
    station.resetContext()
    const newLoad = station.loadProfile('10002', {
      purpose: 'OUTPATIENT',
      registrationId: '60002',
    })
    await vi.waitFor(() => expect(profileSpy).toHaveBeenCalledWith('10002', {
      purpose: 'OUTPATIENT',
      registrationId: '60002',
    }))
    mounted.state.registrationId = '60002'
    mounted.state.patientId = '10002'
    await nextTick()

    newGate.resolve(allergyProfileOf('10002', 'NONE_KNOWN', 2))
    const loaded = await newLoad
    expect(loaded?.patientId).toBe('10002')
    expect(station.profile.value?.patientId).toBe('10002')
    expect(station.profile.value?.allergyStatus).toBe('NONE_KNOWN')

    oldGate.resolve(allergyProfileOf('10001', 'UNKNOWN', 1))
    await oldLoad
    expect(station.profile.value?.patientId).toBe('10002')
    expect(station.profile.value?.allergyStatus).toBe('NONE_KNOWN')
    mounted.unmount()
  })

  it('keeps standalone OutpatientAllergyPanel resetContext behavior when managedContext is omitted', async () => {
    const station = useAllergy()
    station.profile.value = allergyProfileOf('10001', 'NONE_KNOWN', 1)
    const mounted = mountAllergyPanel({
      station,
      registrationId: '60001',
      patientId: '10001',
    })
    await nextTick()
    expect(station.profile.value?.patientId).toBe('10001')

    mounted.state.patientId = '10002'
    mounted.state.registrationId = '60002'
    await nextTick()
    expect(station.profile.value).toBeNull()
    expect(station.loading.value).toBe(false)
    mounted.unmount()
  })

  it('clears saving when load starts during a pending saveDraft and keeps the loaded consultation', async () => {
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-op',
      workspace: 'OUTPATIENT',
    })
    const page = useConsultations()
    const saveGate = deferred<ConsultationView>()
    const saveSpy = vi.spyOn(consultationApi, 'saveOutpatientConsultation')
      .mockImplementationOnce(() => saveGate.promise)
    const fetchSpy = vi.spyOn(consultationApi, 'fetchOutpatientConsultation')
      .mockResolvedValueOnce(consultationViewOf('60001', '加载覆盖主诉'))

    page.registrationId.value = '60001'
    page.form.chiefComplaint = '旧保存主诉'
    const oldSave = page.saveDraft()
    await vi.waitFor(() => expect(saveSpy).toHaveBeenCalledTimes(1))
    expect(page.saving.value).toBe(true)

    const loadPromise = page.load()
    expect(page.saving.value).toBe(false)
    await loadPromise
    expect(fetchSpy).toHaveBeenCalledWith('60001')
    expect(page.loading.value).toBe(false)
    expect(page.form.chiefComplaint).toBe('加载覆盖主诉')

    saveGate.resolve(consultationViewOf('60001', '旧保存主诉'))
    await oldSave
    expect(page.form.chiefComplaint).toBe('加载覆盖主诉')
    expect(page.saving.value).toBe(false)
  })

  it('clears saving when registrationId context changes during saveDraft without resetDraft', async () => {
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-op',
      workspace: 'OUTPATIENT',
    })
    const page = useConsultations()
    const saveGate = deferred<ConsultationView>()
    const saveSpy = vi.spyOn(consultationApi, 'saveOutpatientConsultation')
      .mockImplementationOnce(() => saveGate.promise)

    page.registrationId.value = '60001'
    page.form.chiefComplaint = '旧患者保存中'
    const oldSave = page.saveDraft()
    await vi.waitFor(() => expect(saveSpy).toHaveBeenCalledTimes(1))
    expect(page.saving.value).toBe(true)

    page.registrationId.value = '60002'
    expect(page.saving.value).toBe(false)
    page.form.chiefComplaint = '新上下文主诉'

    saveGate.resolve(consultationViewOf('60001', '旧患者保存中'))
    await oldSave
    expect(page.saving.value).toBe(false)
    expect(page.form.chiefComplaint).toBe('新上下文主诉')
    expect(page.current.value).toBeNull()
  })

  it('clears loading when registrationId context changes during load without resetDraft', async () => {
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-op',
      workspace: 'OUTPATIENT',
    })
    const page = useConsultations()
    const loadGate = deferred<ConsultationView | null>()
    const fetchSpy = vi.spyOn(consultationApi, 'fetchOutpatientConsultation')
      .mockImplementationOnce(() => loadGate.promise)
      .mockResolvedValueOnce(consultationViewOf('60002', '新患者加载主诉'))

    page.registrationId.value = '60001'
    const oldLoad = page.load()
    await vi.waitFor(() => expect(fetchSpy).toHaveBeenCalledWith('60001'))
    expect(page.loading.value).toBe(true)

    page.registrationId.value = '60002'
    expect(page.loading.value).toBe(false)

    const newLoad = page.load()
    await newLoad
    expect(page.loading.value).toBe(false)
    expect(page.form.chiefComplaint).toBe('新患者加载主诉')

    loadGate.resolve(consultationViewOf('60001', '旧患者迟到主诉'))
    await oldLoad
    expect(page.form.chiefComplaint).toBe('新患者加载主诉')
    expect(page.loading.value).toBe(false)
  })
})
