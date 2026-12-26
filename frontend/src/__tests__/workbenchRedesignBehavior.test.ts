import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  computed,
  createRenderer,
  createSSRApp,
  defineComponent,
  h,
  inject,
  provide,
  ssrContextKey,
  type App,
  type ComputedRef,
} from 'vue'
import { renderToString } from 'vue/server-renderer'
import { createPinia, setActivePinia } from 'pinia'
import { ElMessage } from 'element-plus'
import * as admissionApi from '../api/admissions'
import * as bedApi from '../api/beds'
import * as clinicalSafety from '../api/clinicalSafety'
import * as configApi from '../api/config'
import * as encounterApi from '../api/encounters'
import type { BedResource, Ward } from '../api/config'
import type { Encounter } from '../api/encounters'
import type { CriticalValueAlert } from '../api/clinicalSafety'
import { useWorkbench } from '../composables/useWorkbench'
import { useAuthStore } from '../stores/auth'
import { useEmrEditorStore } from '../stores/emrEditor'
import { useInpatientContextStore } from '../stores/inpatientContext'
import WorkbenchHomeView from '../views/WorkbenchHomeView.vue'

const routeState = vi.hoisted(() => ({
  path: '/',
  query: {} as Record<string, string>,
}))
const routerMock = vi.hoisted(() => ({
  push: vi.fn(),
  replace: vi.fn(),
}))

vi.mock('vue-router', () => ({
  useRoute: () => routeState,
  useRouter: () => routerMock,
}))

const SNOWFLAKE_BED_ID = '2135601588222312449'

const SAMPLE_WARD: Ward = {
  wardId: '2001',
  wardCode: 'W01',
  wardName: '内科一病区',
  departmentId: '1001',
  genderPolicy: 'MIXED',
  isolationSupported: false,
  status: 'ACTIVE',
}

const SAMPLE_BEDS: BedResource[] = [
  {
    bedId: SNOWFLAKE_BED_ID,
    wardId: '2001',
    roomId: '3001',
    roomNo: '501',
    bedCode: '501-01',
    bedType: 'STANDARD',
    status: 'OCCUPIED',
    isAddedBed: false,
    currentEncounterId: '9001',
  },
  {
    bedId: '2135601588222312450',
    wardId: '2001',
    roomId: '3001',
    roomNo: '501',
    bedCode: '501-02',
    bedType: 'STANDARD',
    status: 'AVAILABLE',
    isAddedBed: false,
  },
]

const SAMPLE_ENCOUNTER: Encounter = {
  encounterId: '9001',
  inpatientNo: 'IP-20261223-1001',
  applicationId: '101',
  patientId: '10001',
  status: 'IN_HOSPITAL',
  admittingDepartmentId: '1001',
  wardId: '2001',
  bedId: SNOWFLAKE_BED_ID,
  attendingDoctorId: '3001',
  residentDoctorId: null,
  admissionType: 'ELECTIVE',
  admissionDiagnosisName: '社区获得性肺炎',
  admissionTime: '2026-12-23T05:01:00Z',
  expectedDischargeDate: '2026-12-26',
  version: 1,
  createdAt: '2026-12-23T05:01:00Z',
}

const SAMPLE_ALERT: CriticalValueAlert = {
  alertId: 'alert-1',
  alertNo: 'CV-20261222-001',
  encounterId: '9001',
  inpatientNo: 'IP-20261223-1001',
  bedCode: '501-01',
  sourceType: 'LAB',
  itemName: '血钾',
  valueText: '6.8 mmol/L',
  refRange: '3.5-5.3',
  reportedAt: '2026-12-22T04:00:00Z',
  deadlineAt: '2026-12-22T04:30:00Z',
  status: 'UNACKED',
  escalated: false,
  actionNote: null,
  handledBy: null,
  handledAt: null,
  linkedEmrRecordId: null,
  createdAt: '2026-12-22T04:00:00Z',
  version: 1,
}

function pageResult<T>(items: T[], total = items.length) {
  return {
    items,
    page: 1,
    size: 20,
    total,
    pages: total > 0 ? 1 : 0,
  }
}

function deferred<T>() {
  let resolve: (value: T) => void = () => undefined
  let reject: (reason?: unknown) => void = () => undefined
  const promise = new Promise<T>((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
}

interface HomeMockOptions {
  encounters?: Encounter[]
  pendingAccept?: number
  emptyBeds?: number
  wards?: Ward[]
  bedsByWard?: Record<string, BedResource[] | 'reject'>
  criticalAlerts?: CriticalValueAlert[]
}

function setupHomeMocks(options: HomeMockOptions = {}) {
  const encounters = options.encounters ?? []
  const admissionSpy = vi.spyOn(admissionApi, 'fetchApplications')
    .mockResolvedValue(pageResult([], options.pendingAccept ?? 0))
  vi.spyOn(encounterApi, 'fetchEncounters').mockImplementation(async (query) => {
    if (query?.status === 'IN_HOSPITAL') {
      return pageResult(encounters.filter((row) => row.status === 'IN_HOSPITAL'))
    }
    if (query?.status === 'PRE_ADMISSION') {
      return pageResult(encounters.filter((row) => row.status === 'PRE_ADMISSION'))
    }
    return pageResult([])
  })
  vi.spyOn(bedApi, 'fetchBedAvailability')
    .mockResolvedValue(pageResult<BedResource>([], options.emptyBeds ?? 0))
  vi.spyOn(configApi, 'fetchWards').mockResolvedValue(options.wards ?? [])
  vi.spyOn(bedApi, 'fetchWardBeds').mockImplementation(async (wardId: string) => {
    const value = options.bedsByWard?.[wardId]
    if (value === 'reject') {
      throw new Error(`ward ${wardId} unavailable`)
    }
    return value ?? []
  })
  const criticalSpy = vi.spyOn(clinicalSafety, 'listCriticalValues')
    .mockResolvedValue(options.criticalAlerts ?? [])
  return { admissionSpy, criticalSpy }
}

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

const minimalRenderer = createRenderer<HostNode, HostNode>({
  patchProp() {},
  insert(child, parent) {
    child.parent = parent
    parent.children.push(child)
  },
  remove(child) {
    if (!child.parent) {
      return
    }
    const index = child.parent.children.indexOf(child)
    if (index >= 0) {
      child.parent.children.splice(index, 1)
    }
    child.parent = null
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

const TABLE_ROW_KEY: symbol = Symbol('workbench-table-row')

const TableRowHost = defineComponent({
  name: 'TableRowHost',
  props: {
    row: { type: Object, required: true },
  },
  setup(props, { slots }) {
    provide(TABLE_ROW_KEY, computed(() => props.row as Record<string, unknown>))
    return () => h('tr', slots.default?.())
  },
})

function registerElementStubs(app: App) {
  app.component('ElButton', defineComponent({
    name: 'ElButton',
    inheritAttrs: false,
    setup(_, { attrs, slots }) {
      return () => h('button', { ...attrs, type: 'button' }, slots.default?.())
    },
  }))
  app.component('ElInput', defineComponent({
    name: 'ElInput',
    inheritAttrs: false,
    props: { modelValue: { type: [String, Number], default: '' } },
    setup(props) {
      return () => h('input', { value: props.modelValue })
    },
  }))
  app.component('ElAlert', defineComponent({
    name: 'ElAlert',
    inheritAttrs: false,
    setup(_, { attrs }) {
      return () => h(
        'div',
        { 'data-alert': String(attrs.type ?? '') },
        typeof attrs.title === 'string' ? attrs.title : '',
      )
    },
  }))
  app.component('ElTag', defineComponent({
    name: 'ElTag',
    inheritAttrs: false,
    setup(_, { slots }) {
      return () => h('span', slots.default?.())
    },
  }))
  app.component('ElTable', defineComponent({
    name: 'ElTable',
    inheritAttrs: false,
    props: {
      data: { type: Array, default: () => [] },
    },
    setup(props, { slots }) {
      return () => h(
        'table',
        (props.data as Array<Record<string, unknown>>).map((row, index) => h(
          TableRowHost,
          { key: index, row },
          { default: () => slots.default?.() },
        )),
      )
    },
  }))
  app.component('ElTableColumn', defineComponent({
    name: 'ElTableColumn',
    inheritAttrs: false,
    setup(_, { slots }) {
      const rowRef = inject<ComputedRef<Record<string, unknown>> | null>(TABLE_ROW_KEY, null)
      return () => {
        const row = rowRef?.value ?? {}
        return h('td', slots.default ? slots.default({ row }) : [])
      }
    },
  }))
  app.component('ElDrawer', defineComponent({
    name: 'ElDrawer',
    inheritAttrs: false,
    props: { modelValue: { type: Boolean, default: false } },
    setup(_, { attrs, slots }) {
      return () => h('section', { class: 'el-drawer-stub', title: String(attrs.title ?? '') }, slots.default?.())
    },
  }))
  app.component('ElTabs', defineComponent({
    name: 'ElTabs',
    inheritAttrs: false,
    setup(_, { slots }) {
      return () => h('div', { class: 'el-tabs-stub' }, slots.default?.())
    },
  }))
  app.component('ElTabPane', defineComponent({
    name: 'ElTabPane',
    inheritAttrs: false,
    setup(_, { slots }) {
      return () => h('div', { class: 'el-tab-pane-stub' }, slots.default?.())
    },
  }))
  for (const name of ['ElSelect', 'ElOption', 'ElSwitch', 'ElCard', 'ElMenu', 'ElMenuItem']) {
    app.component(name, defineComponent({
      name,
      inheritAttrs: false,
      setup(_, { slots }) {
        return () => h('div', slots.default?.())
      },
    }))
  }
  app.directive('loading', { getSSRProps: () => ({}) })
}

function captureWorkbenchHome() {
  let captured: Record<string, any> | null = null
  const wrapper = defineComponent({
    setup() {
      const target = WorkbenchHomeView as unknown as {
        setup: (props: unknown, ctx: unknown) => Record<string, any>
      }
      captured = target.setup({}, { expose: () => undefined })
      return () => h('div', 'ok')
    },
  })
  const app = minimalRenderer.createApp(wrapper)
  app.config.warnHandler = () => undefined
  app.provide(ssrContextKey, { modules: new Set<string>() })
  registerElementStubs(app)
  app.mount(hostNode('root'))
  return {
    bindings: captured as unknown as Record<string, any>,
    unmount: () => app.unmount(),
  }
}

async function renderWorkbenchReplay(
  bindings: Record<string, any>,
  pinia: ReturnType<typeof createPinia>,
) {
  const shellStub = defineComponent({
    name: 'AppShellStub',
    setup(_, { slots }) {
      return () => h('div', { class: 'app-shell-stub' }, slots.default?.())
    },
  })
  const replayBindings = { ...bindings, AppShell: shellStub }
  const replay = defineComponent({
    setup: () => replayBindings,
    ssrRender: (WorkbenchHomeView as any).ssrRender,
  } as any)
  const app = createSSRApp(replay)
  app.config.warnHandler = () => undefined
  app.use(pinia)
  registerElementStubs(app)
  return renderToString(app)
}

function signIn(roles: Array<'DOCTOR' | 'RESIDENT' | 'NURSE'>, wardIds: string[] = ['W01']) {
  const auth = useAuthStore()
  auth.setSession({
    userId: '90003',
    username: 'demo_user',
    roles,
    token: 'tok-workbench',
    wardIds,
    departmentId: '1001',
    workspace: 'INPATIENT',
  })
}

describe('Inpatient workbench redesign behavior', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
    routeState.path = '/'
    routeState.query = {}
    routerMock.push.mockReset()
    routerMock.replace.mockReset()
    vi.spyOn(ElMessage, 'error').mockImplementation((() => undefined) as never)
    vi.spyOn(ElMessage, 'warning').mockImplementation((() => undefined) as never)
    vi.spyOn(ElMessage, 'success').mockImplementation((() => undefined) as never)
  })

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('loads ward bed directory concurrently and keeps remaining wards when one ward fetch fails', async () => {
    const wards: Ward[] = [
      SAMPLE_WARD,
      {
        wardId: '2002',
        wardCode: 'W02',
        wardName: '外科二病区',
        departmentId: '1001',
        genderPolicy: 'MIXED',
        isolationSupported: false,
        status: 'ACTIVE',
      },
    ]
    const wardsSpy = vi.spyOn(configApi, 'fetchWards').mockResolvedValue(wards)
    const bedsSpy = vi.spyOn(bedApi, 'fetchWardBeds').mockImplementation(async (wardId: string) => {
      if (wardId === '2001') {
        return SAMPLE_BEDS
      }
      throw new Error('ward 2002 unavailable')
    })

    const workbench = useWorkbench()
    workbench.errorMessage.value = '既有概览错误'
    await workbench.loadWardBedDirectory()

    expect(wardsSpy).toHaveBeenCalledTimes(1)
    expect(bedsSpy).toHaveBeenCalledWith('2001')
    expect(bedsSpy).toHaveBeenCalledWith('2002')
    expect(workbench.wards.value.map((ward) => ward.wardId)).toEqual(['2001', '2002'])
    expect(workbench.wardBeds.value.map((bed) => bed.bedCode)).toEqual(['501-01', '501-02'])
    expect(workbench.errorMessage.value).toBe('既有概览错误')
  })

  it('drops a stale ward directory response when a newer refresh has already started', async () => {
    const staleGate = deferred<Ward[]>()
    const wardsSpy = vi.spyOn(configApi, 'fetchWards')
      .mockImplementationOnce(() => staleGate.promise)
      .mockResolvedValueOnce([
        {
          wardId: '3002',
          wardCode: 'W09',
          wardName: '新病区',
          departmentId: '1001',
          genderPolicy: 'MIXED',
          isolationSupported: false,
          status: 'ACTIVE',
        },
      ])
    vi.spyOn(bedApi, 'fetchWardBeds').mockResolvedValue([
      {
        bedId: 'new-bed',
        wardId: '3002',
        roomId: '3999',
        roomNo: '901',
        bedCode: '901-01',
        bedType: 'STANDARD',
        status: 'AVAILABLE',
        isAddedBed: false,
      },
    ])

    const workbench = useWorkbench()
    const staleLoad = workbench.loadWardBedDirectory()
    const freshLoad = workbench.loadWardBedDirectory()
    await freshLoad

    expect(wardsSpy).toHaveBeenCalledTimes(2)
    expect(workbench.wards.value.map((ward) => ward.wardId)).toEqual(['3002'])
    expect(workbench.wardBeds.value.map((bed) => bed.bedId)).toEqual(['new-bed'])

    staleGate.resolve([
      {
        wardId: '2001',
        wardCode: 'W01',
        wardName: '旧病区',
        departmentId: '1001',
        genderPolicy: 'MIXED',
        isolationSupported: false,
        status: 'ACTIVE',
      },
    ])
    await staleLoad

    expect(workbench.wards.value.map((ward) => ward.wardId)).toEqual(['3002'])
    expect(workbench.wardBeds.value.map((bed) => bed.bedId)).toEqual(['new-bed'])
    expect(workbench.errorMessage.value).toBe('')
  })

  it('renders readable bed code and Chinese roles after mount with a single fetchApplications call', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    signIn(['DOCTOR', 'RESIDENT'], ['W01'])
    const { admissionSpy, criticalSpy } = setupHomeMocks({
      encounters: [SAMPLE_ENCOUNTER],
      pendingAccept: 2,
      emptyBeds: 1,
      wards: [SAMPLE_WARD],
      bedsByWard: { '2001': SAMPLE_BEDS },
    })

    const mounted = captureWorkbenchHome()
    const bindings = mounted.bindings
    await vi.waitFor(() => {
      expect(bindings.workbench.encounters.value).toHaveLength(1)
      expect(bindings.workbench.wardBeds.value).toHaveLength(2)
      expect(criticalSpy).toHaveBeenCalledWith('2001', { status: 'UNACKED' })
    })

    expect(admissionSpy).toHaveBeenCalledTimes(1)
    expect(bindings.workbench.lastLoadedAt.value).toMatch(/^\d{2}:\d{2}:\d{2}$/)
    expect(bindings.workbench.inHospitalCount.value).toBe(1)
    expect(bindings.workbench.pendingAcceptCount.value).toBe(2)

    const html = await renderWorkbenchReplay(bindings, pinia)
    expect(html).toContain('501-01')
    expect(html).toContain('内科一病区')
    expect(html).toContain('医生')
    expect(html).toContain('住院医师')
    expect(html).toContain('IP-20261223-1001')
    expect(html).not.toContain(SNOWFLAKE_BED_ID)
    expect(html).not.toContain('DOCTOR、RESIDENT')
    expect(html).not.toContain('DOCTOR')
    expect(html).not.toContain('RESIDENT')
    mounted.unmount()
  })

  it('queries and renders top critical alert banner from the user ward when there are zero inpatients', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    signIn(['NURSE'], ['W01'])
    const { criticalSpy } = setupHomeMocks({
      encounters: [],
      pendingAccept: 0,
      emptyBeds: 0,
      wards: [SAMPLE_WARD],
      bedsByWard: { '2001': [] },
      criticalAlerts: [SAMPLE_ALERT],
    })

    const mounted = captureWorkbenchHome()
    const bindings = mounted.bindings
    await vi.waitFor(() => {
      expect(bindings.criticalAlerts.value).toBe(1)
      expect(criticalSpy).toHaveBeenCalledWith('2001', { status: 'UNACKED' })
    })

    const html = await renderWorkbenchReplay(bindings, pinia)
    expect(html).toContain('data-alert="error"')
    expect(html).toContain('有 1 条危急值未签收，请优先处置')
    mounted.unmount()
  })

  it('writes inpatient context and emr store when opening chart and passes encounterId to orders', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    signIn(['DOCTOR', 'RESIDENT'], ['W01'])
    setupHomeMocks({
      encounters: [SAMPLE_ENCOUNTER],
      pendingAccept: 0,
      emptyBeds: 1,
      wards: [SAMPLE_WARD],
      bedsByWard: { '2001': SAMPLE_BEDS },
    })

    const mounted = captureWorkbenchHome()
    const bindings = mounted.bindings
    await vi.waitFor(() => {
      expect(bindings.workbench.encounters.value).toHaveLength(1)
      expect(bindings.workbench.wardBeds.value).toHaveLength(2)
    })

    const row = bindings.workbench.encounters.value[0] as Encounter
    const inpatientContext = useInpatientContextStore()
    const emrStore = useEmrEditorStore()
    emrStore.setCategory('OUTPATIENT')
    emrStore.encounterId = 'old-encounter'
    inpatientContext.clear()
    routerMock.push.mockClear()

    bindings.navigateWithEncounter(row, 'emr')

    expect(inpatientContext.current).toEqual({
      encounterId: '9001',
      patientId: '10001',
      inpatientNo: 'IP-20261223-1001',
      wardId: '2001',
      bedCode: '501-01',
    })
    expect(emrStore.category).toBe('INPATIENT')
    expect(emrStore.encounterId).toBe('9001')
    expect(routerMock.push).toHaveBeenCalledWith('/emr')

    routerMock.push.mockClear()
    bindings.navigateWithEncounter(row, 'orders')
    expect(routerMock.push).toHaveBeenCalledWith({
      path: '/orders',
      query: { encounterId: '9001' },
    })
    mounted.unmount()
  })
})
