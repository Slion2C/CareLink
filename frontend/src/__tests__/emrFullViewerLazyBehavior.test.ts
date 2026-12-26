import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createRenderer, createSSRApp, defineComponent, h, ssrContextKey, type App } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { ElMessage } from 'element-plus'
import * as callApi from '../api/outpatientCall'
import * as allergyApi from '../api/allergy'
import * as consultationApi from '../api/consultations'
import * as aiApi from '../api/ai'
import * as emrApi from '../api/emr'
import type { EmrRecord, EmrVersion } from '../api/emr'
import type { OutpatientCallQueueView, OutpatientCallView } from '../api/outpatientCall'
import { useEmrFullViewer } from '../composables/useEmrFullViewer'
import { useAuthStore } from '../stores/auth'
import OutpatientStationView from '../views/OutpatientStationView.vue'
import EmrFullRecordDrawer from '../components/emr/EmrFullRecordDrawer.vue'

const routeState = vi.hoisted(() => ({
  query: {} as Record<string, string>,
}))
const routerMock = vi.hoisted(() => ({
  push: vi.fn(),
}))

vi.mock('vue-router', () => ({
  useRoute: () => routeState,
  useRouter: () => routerMock,
}))

interface HostNode {
  kind: string
  tag?: string
  text?: string
  children: HostNode[]
  parent?: HostNode | null
}

function hostNode(tag = ''): HostNode {
  return { kind: tag ? 'element' : 'node', tag, children: [], parent: null }
}

function captureComponentSetup(component: unknown) {
  let captured: Record<string, any> | null = null
  const root = hostNode('root')
  const renderer = createRenderer<HostNode, HostNode>({
    patchProp() {},
    insert(child, parent) {
      child.parent = parent
      parent.children.push(child)
    },
    remove(child) {
      if (child.parent) {
        child.parent.children = child.parent.children.filter((row) => row !== child)
      }
    },
    createElement(tag) {
      return hostNode(tag)
    },
    createText(text) {
      const node = hostNode()
      node.kind = 'text'
      node.text = text
      return node
    },
    createComment(text) {
      const node = hostNode()
      node.kind = 'comment'
      node.text = text
      return node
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
  const wrapper = defineComponent({
    setup() {
      const target = component as { setup: (props: unknown, ctx: unknown) => Record<string, any> }
      captured = target.setup({}, { expose: () => undefined })
      return () => h('div', 'ok')
    },
  })
  const app = renderer.createApp(wrapper)
  app.config.warnHandler = () => undefined
  app.provide(ssrContextKey, { modules: new Set<string>() })
  app.mount(root)
  return {
    bindings: captured as unknown as Record<string, any>,
    unmount: () => app.unmount(),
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
  app.component('ElDrawer', defineComponent({
    name: 'ElDrawer',
    inheritAttrs: false,
    setup(_, { attrs, slots }) {
      return () => h('section', { class: 'el-drawer-stub', 'data-open': String(attrs.modelValue ?? false) }, [
        h('h2', typeof attrs.title === 'string' ? attrs.title : ''),
        slots.default?.(),
      ])
    },
  }))
}

function callViewOf(): OutpatientCallView {
  return {
    registrationId: '60001',
    patientId: '10001',
    doctorId: '3001',
    departmentId: '1001',
    visitDate: '2026-12-22',
    queueNo: 1,
    status: 'IN_PROGRESS',
    calledAt: '2026-12-22T04:05:00Z',
    calledBy: '3001',
    callCount: 1,
    skipReason: null,
  }
}

function queueViewOf(visitDate: string, currentCall: OutpatientCallView | null): OutpatientCallQueueView {
  return { doctorId: '3001', visitDate, currentCall, waiting: [] }
}

const sampleRecord: EmrRecord = {
  recordId: '8801',
  recordNo: 'EMR-8801',
  emrCategory: 'OUTPATIENT',
  encounterId: null,
  registrationId: '60001',
  patientId: '10001',
  recordType: 'OUTPATIENT_INITIAL',
  title: '门诊初诊病历',
  recordDate: '2026-12-22',
  recordSeq: 1,
  templateId: '10',
  templateVersion: '1.0',
  authorDoctorId: '3001',
  departmentId: '1001',
  status: 'DRAFT',
  reviewStage: 'NONE',
  dueRule: null,
  dueAt: null,
  qcStatus: null,
  qcReturnReason: null,
  qcRevisionNotice: false,
  currentVersionId: 'v2',
  creationSource: 'AI_GENERATED',
  signedAt: null,
  signedBy: null,
  archivedAt: null,
  version: 1,
  createdAt: '2026-12-22T06:30:00Z',
}

const sampleVersions: EmrVersion[] = [
  {
    versionId: 'v1',
    recordId: '8801',
    versionNo: 1,
    sections: [
      { code: 'chiefComplaint', title: '主诉', content: '初版主诉' },
      { code: 'physicalExam', title: '体格检查', content: '' },
    ],
    contentHash: 'abcdef1234567890',
    source: 'AI_GENERATED',
    changeReason: null,
    versionStatus: 'ACTIVE',
    aiGenerationId: 'g1',
    basedOnVersionId: null,
    createdBy: '90003',
    createdAt: '2026-12-22T06:30:00Z',
  },
  {
    versionId: 'v2',
    recordId: '8801',
    versionNo: 2,
    sections: [
      { code: 'chiefComplaint', title: '主诉', content: '修订主诉' },
      { code: 'physicalExam', title: '体格检查', content: '' },
      { code: 'treatmentPlan', title: '处理计划', content: '完善血常规检查，3日复诊' },
    ],
    contentHash: '9999991234567890',
    source: 'MANUAL',
    changeReason: '补充随访',
    versionStatus: 'ACTIVE',
    aiGenerationId: null,
    basedOnVersionId: 'v1',
    createdBy: '90003',
    createdAt: '2026-12-22T06:32:00Z',
  },
]

describe('Lazy EMR Full Viewer & Auto Past-History Behavior', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
    routeState.query = {}
    routerMock.push.mockReset()
  })

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('auto triggers silent past-history extraction on arrival confirmation without red toast on failure', async () => {
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-op',
      workspace: 'OUTPATIENT',
    })
    routeState.query = { registrationId: '60001', patientId: '10001' }
    const call = callViewOf()
    vi.spyOn(callApi, 'getOutpatientCallQueue').mockImplementation(async (visitDate) => {
      const date = visitDate ?? '2026-12-22'
      return queueViewOf(date, { ...call, visitDate: date })
    })
    vi.spyOn(allergyApi, 'getAllergyProfile').mockResolvedValue({
      patientId: '10001',
      allergyStatus: 'NONE_KNOWN',
      version: 1,
      reviewedBy: '3001',
      reviewedAt: '2026-12-22T00:00:00Z',
      updatedAt: '2026-12-22T00:00:00Z',
      items: [],
    })
    vi.spyOn(consultationApi, 'fetchOutpatientConsultation').mockResolvedValue(null)
    const extractSpy = vi.spyOn(aiApi, 'executeEmrHistoryTool')
      .mockRejectedValue(new Error('AI 服务暂不可用'))
    const errorSpy = vi.spyOn(ElMessage, 'error')
      .mockImplementation((() => undefined) as never)

    const mounted = captureComponentSetup(OutpatientStationView)
    const bindings = mounted.bindings
    await bindings.callStation.loadQueue('2026-12-22')
    await bindings.confirmSelectedArrival()

    expect(extractSpy).toHaveBeenCalledTimes(1)
    expect(extractSpy.mock.calls[0]?.[0]).toEqual({
      args: {
        patientId: '10001',
        registrationId: '60001',
        synthesizePastHistory: 'true',
      },
    })
    expect(errorSpy).not.toHaveBeenCalled()
    expect(bindings.consultationStation.errorMessage.value).toBe('')
    expect(bindings.consultationStation.pastHistoryError.value).toContain('AI 服务暂不可用')
    expect(bindings.consultationStation.extractingPastHistory.value).toBe(false)
    expect(bindings.consultationStation.form.pastHistory).toBe('')
    mounted.unmount()
  })

  it('keeps viewer lazy, degrades evidence failure safely, and renders drawer with empty sections', async () => {
    const recordSpy = vi.spyOn(emrApi, 'fetchEmrRecord').mockResolvedValue(sampleRecord)
    const versionsSpy = vi.spyOn(emrApi, 'fetchEmrVersions').mockResolvedValue(sampleVersions)
    const evidenceSpy = vi.spyOn(emrApi, 'fetchEmrEvidence').mockRejectedValue(new Error('证据接口暂时不可用'))

    const viewer = useEmrFullViewer()
    expect(recordSpy).not.toHaveBeenCalled()
    expect(versionsSpy).not.toHaveBeenCalled()
    expect(evidenceSpy).not.toHaveBeenCalled()
    expect(viewer.open.value).toBe(false)

    await viewer.openRecord('8801')
    expect(recordSpy).toHaveBeenCalledWith('8801')
    expect(versionsSpy).toHaveBeenCalledWith('8801')
    expect(evidenceSpy).toHaveBeenCalledWith('8801')
    expect(viewer.open.value).toBe(true)
    expect(viewer.record.value?.recordNo).toBe('EMR-8801')
    expect(viewer.selectedVersion.value?.versionNo).toBe(2)
    expect(viewer.evidences.value).toEqual([])
    expect(viewer.evidenceWarning.value).toContain('证据接口暂时不可用')

    const pinia = createPinia()
    const app = createSSRApp(defineComponent({
      setup() {
        return () => h(EmrFullRecordDrawer, { viewer })
      },
    }))
    app.config.warnHandler = () => undefined
    app.use(pinia)
    registerElementStubs(app)
    const html = await renderToString(app)

    expect(html).toContain('完整病历')
    expect(html).toContain('门诊初诊病历')
    expect(html).toContain('EMR-8801')
    expect(html).not.toContain('999999123456')
    expect(html).not.toContain('内容哈希')
    expect(html).toContain('修订主诉')
    expect(html).toContain('完善血常规检查，3日复诊')
    expect(html).toContain('未填写')
    expect(html).not.toContain('正常')
    expect(html).toContain('证据接口暂时不可用')
    expect(html).toContain('前往电子病历工作台编辑/签名')
    expect(html).toContain('关闭')
    viewer.dispose()
  })
})
