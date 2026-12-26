import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  createRenderer,
  createSSRApp,
  defineComponent,
  h,
  nextTick,
  reactive,
  ssrContextKey,
  type App,
} from 'vue'
import { renderToString } from 'vue/server-renderer'
import { createPinia, setActivePinia } from 'pinia'
import { ElMessage } from 'element-plus'
import CanvasBedMap, { type BedInfo } from '../components/CanvasBedMap.vue'
import BedBoardView from '../views/BedBoardView.vue'
import {
  computeCadLayoutMetrics,
  computeFitTransform,
} from '../components/beds/cadLayoutHelpers'
import * as configApi from '../api/config'
import * as bedApi from '../api/beds'
import * as encounterApi from '../api/encounters'
import type { BedResource, Ward } from '../api/config'
import type { Encounter } from '../api/encounters'
import { useAuthStore } from '../stores/auth'

const routeState = vi.hoisted(() => ({
  query: {} as Record<string, string>,
}))
const routerMock = vi.hoisted(() => ({
  push: vi.fn(),
  replace: vi.fn(),
}))

vi.mock('vue-router', async () => {
  const { reactive } = await import('vue')
  const state = reactive(routeState)
  return {
    useRoute: () => state,
    useRouter: () => routerMock,
  }
})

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
  for (const name of [
    'ElSelect', 'ElOption', 'ElRadioGroup', 'ElRadioButton',
    'ElDescriptions', 'ElDescriptionsItem', 'ElDialog',
  ]) {
    app.component(name, defineComponent({
      name,
      inheritAttrs: false,
      props: {
        label: { type: String, default: '' },
        modelValue: { type: [String, Number, Boolean], default: undefined },
      },
      setup(_, { attrs, slots }) {
        return () => h('div', { 'data-stub': name, ...attrs }, [
          slots.default?.(),
          slots.footer?.(),
        ])
      },
    }))
  }
}

function captureComponent(
  component: unknown,
  options: {
    props?: Record<string, any>
    beforeMount?: (bindings: Record<string, any>) => void
  } = {},
) {
  let captured: Record<string, any> | null = null
  const wrapper = defineComponent({
    setup() {
      const target = component as unknown as {
        setup: (props: unknown, ctx: unknown) => Record<string, any>
      }
      captured = target.setup(options.props ?? {}, { expose: () => undefined })
      options.beforeMount?.(captured)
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

let rafQueue = new Map<number, FrameRequestCallback>()
let rafSeq = 0

function flushRaf() {
  const callbacks = Array.from(rafQueue.values())
  rafQueue.clear()
  for (const cb of callbacks) {
    cb(16)
  }
}

function createCanvasContext() {
  return new Proxy(
    {
      measureText: (text: string) => ({ width: String(text).length * 7 }),
    } as Record<string, any>,
    {
      get(target, prop) {
        if (typeof prop === 'symbol') {
          return undefined
        }
        if (prop in target) {
          return target[prop]
        }
        return () => undefined
      },
      set(target, prop, value) {
        target[String(prop)] = value
        return true
      },
    },
  )
}

function bedInfo(
  overrides: Partial<BedInfo> & Pick<BedInfo, 'id' | 'roomNo' | 'bedCode'>,
): BedInfo {
  return {
    wardName: '内科一病区',
    bedType: 'FORMAL',
    roomType: '双人间',
    genderLimit: '不限',
    isolationLevel: '无',
    dailyFee: 120,
    status: 'AVAILABLE',
    lockVersion: 1,
    ...overrides,
  }
}

function mountCanvasMap(
  initialProps: Record<string, any>,
  viewport = { width: 900, height: 500 },
) {
  const props = reactive({
    floor: '3F',
    wardName: '内科一病区',
    beds: [] as BedInfo[],
    activeFilter: 'ALL',
    selectedBedId: null as string | null,
    aiRecommendedMap: new Map(),
    criticalBedNos: new Set<string>(),
    allergyBedNos: new Set<string>(),
    ...initialProps,
  })
  const ctx = createCanvasContext()
  const canvas = {
    width: 0,
    height: 0,
    style: {} as Record<string, string>,
    getContext: () => ctx,
    getBoundingClientRect: () => ({
      left: 0,
      top: 0,
      right: viewport.width,
      bottom: viewport.height,
      width: viewport.width,
      height: viewport.height,
    }),
  }
  const container = {
    clientWidth: viewport.width,
    clientHeight: viewport.height,
  }
  const mounted = captureComponent(CanvasBedMap, {
    props,
    beforeMount: (bindings) => {
      bindings.containerRef.value = container
      bindings.canvasRef.value = canvas
    },
  })
  return { ...mounted, props, container, canvas }
}

describe('Bed board CAD layout behavior', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
    routeState.query = {}
    routerMock.push.mockReset()
    routerMock.replace.mockReset()
    rafQueue = new Map()
    rafSeq = 0
    vi.stubGlobal('window', {
      devicePixelRatio: 1,
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
    })
    vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => {
      const id = ++rafSeq
      rafQueue.set(id, cb)
      return id
    })
    vi.stubGlobal('cancelAnimationFrame', (id: number) => {
      rafQueue.delete(id)
    })
    vi.spyOn(ElMessage, 'error').mockImplementation((() => undefined) as never)
    vi.spyOn(ElMessage, 'warning').mockImplementation((() => undefined) as never)
    vi.spyOn(ElMessage, 'success').mockImplementation((() => undefined) as never)
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  it('renders single-wing and dual-wing CAD maps, ignores ordinary wheel, zooms with Ctrl+wheel, and resets to fit scale', () => {
    const singleBeds = [
      bedInfo({ id: 'bed-1', roomNo: '501', bedCode: '501-01', status: 'OCCUPIED', patientName: '患者 10001' }),
      bedInfo({ id: 'bed-2', roomNo: '501', bedCode: '501-02' }),
    ]
    const dualBeds = [
      ...singleBeds,
      bedInfo({ id: 'bed-3', roomNo: '502', bedCode: '502-01' }),
      bedInfo({ id: 'bed-4', roomNo: '502', bedCode: '502-02', status: 'RESERVED' }),
    ]

    const single = mountCanvasMap({ beds: singleBeds, wardName: '内科一病区' })
    expect(() => flushRaf()).not.toThrow()
    const singleMetrics = computeCadLayoutMetrics(1)
    const singleFit = computeFitTransform(900, 500, singleMetrics.worldW, singleMetrics.worldH)
    expect(single.bindings.scale.value).toBeCloseTo(singleFit.scale, 5)

    const initialScale = single.bindings.scale.value
    const ordinaryPrevent = vi.fn()
    single.bindings.onWheel({
      ctrlKey: false,
      metaKey: false,
      deltaY: -100,
      clientX: 450,
      clientY: 250,
      preventDefault: ordinaryPrevent,
    })
    expect(single.bindings.scale.value).toBeCloseTo(initialScale, 5)
    expect(ordinaryPrevent).not.toHaveBeenCalled()

    const ctrlPrevent = vi.fn()
    single.bindings.onWheel({
      ctrlKey: true,
      metaKey: false,
      deltaY: -100,
      clientX: 450,
      clientY: 250,
      preventDefault: ctrlPrevent,
    })
    expect(ctrlPrevent).toHaveBeenCalledTimes(1)
    expect(single.bindings.scale.value).toBeGreaterThan(initialScale)
    expect(() => flushRaf()).not.toThrow()

    single.bindings.resetView()
    expect(single.bindings.scale.value).toBeCloseTo(singleFit.scale, 5)
    expect(() => flushRaf()).not.toThrow()
    single.unmount()

    const dual = mountCanvasMap({ beds: dualBeds, wardName: '内科一病区' })
    expect(() => flushRaf()).not.toThrow()
    const dualMetrics = computeCadLayoutMetrics(2)
    const dualFit = computeFitTransform(900, 500, dualMetrics.worldW, dualMetrics.worldH)
    expect(dual.bindings.scale.value).toBeCloseTo(dualFit.scale, 5)
    dual.unmount()

    const source = readFileSync(resolve(__dirname, '../components/CanvasBedMap.vue'), 'utf8')
    expect(source).toContain('Ctrl + 滚轮缩放 · 拖拽平移 · 点击床位查看联动详情')
    expect(source).toContain('@wheel="onWheel"')
    expect(source).not.toContain('@wheel.prevent')
    expect(source).toContain('height: clamp(600px, calc(100vh - 190px), 920px);')
  })

  it('passes selected ward name to CanvasBedMap and auto-selects the encounter bed from query on BedBoardView mount', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const auth = useAuthStore()
    auth.setSession({
      userId: '90004',
      username: 'demo_head_nurse',
      roles: ['HEAD_NURSE'],
      token: 'tok-bed',
      wardIds: ['2001'],
      departmentId: '1001',
      workspace: 'INPATIENT',
    })
    routeState.query = { encounterId: '9001' }

    const ward: Ward = {
      wardId: '2001',
      wardCode: 'W01',
      wardName: '内科一病区',
      departmentId: '1001',
      genderPolicy: 'MIXED',
      isolationSupported: false,
      status: 'ACTIVE',
    }
    const beds: BedResource[] = [
      {
        bedId: 'bed-501-01',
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
        bedId: 'bed-501-02',
        wardId: '2001',
        roomId: '3001',
        roomNo: '501',
        bedCode: '501-02',
        bedType: 'STANDARD',
        status: 'AVAILABLE',
        isAddedBed: false,
      },
    ]
    const encounter: Encounter = {
      encounterId: '9001',
      inpatientNo: 'IP-20261223-1001',
      applicationId: '101',
      patientId: '10001',
      status: 'IN_HOSPITAL',
      admittingDepartmentId: '1001',
      wardId: '2001',
      bedId: 'bed-501-01',
      admissionType: 'ELECTIVE',
      admissionDiagnosisName: '社区获得性肺炎',
      version: 1,
      createdAt: '2026-12-22T00:00:00Z',
    }

    vi.spyOn(configApi, 'fetchWards').mockResolvedValue([ward])
    vi.spyOn(bedApi, 'fetchWardBeds').mockResolvedValue(beds)
    vi.spyOn(encounterApi, 'fetchEncounters').mockImplementation(async (query) => {
      if (query?.status === 'IN_HOSPITAL') {
        return { items: [encounter], page: 1, size: 20, total: 1, pages: 1 }
      }
      return { items: [], page: 1, size: 20, total: 0, pages: 0 }
    })

    const mounted = captureComponent(BedBoardView)
    const bindings = mounted.bindings
    await vi.waitFor(() => {
      expect(bindings.selectedBed.value?.bedCode).toBe('501-01')
      expect(bindings.board.beds.value).toHaveLength(2)
    })

    expect(bindings.selectedEncounterId.value).toBe('9001')
    expect(bindings.selectedWard.value?.wardName).toBe('内科一病区')
    expect(bindings.selectedBed.value?.bedId).toBe('bed-501-01')
    expect(bindings.targetBedId.value).toBe('bed-501-01')

    const appShellStub = defineComponent({
      name: 'AppShellStub',
      setup(_, { slots }) {
        return () => h('div', { class: 'app-shell-stub' }, slots.default?.())
      },
    })
    const canvasStub = defineComponent({
      name: 'CanvasBedMapStub',
      inheritAttrs: false,
      props: {
        wardName: { type: String, default: '' },
        selectedBedId: { type: String, default: '' },
        beds: { type: Array, default: () => [] },
      },
      setup(props) {
        return () => h('div', {
          class: 'canvas-bed-map-stub',
          'data-ward-name': props.wardName,
          'data-selected-bed-id': props.selectedBedId,
          'data-bed-count': String(props.beds.length),
        })
      },
    })
    const replayBindings = { ...bindings, AppShell: appShellStub, CanvasBedMap: canvasStub }
    const replay = defineComponent({
      setup: () => replayBindings,
      ssrRender: (BedBoardView as any).ssrRender,
    } as any)
    const app = createSSRApp(replay)
    app.config.warnHandler = () => undefined
    app.use(pinia)
    registerElementStubs(app)
    const html = await renderToString(app)
    expect(html).toContain('data-ward-name="内科一病区"')
    expect(html).toContain('data-selected-bed-id="bed-501-01"')
    expect(html).toContain('data-bed-count="2"')
    mounted.unmount()
  })

  it('BedBoardView switches occupied bed/patient on same-page query.encounterId change and falls back on invalid/cleared query', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const auth = useAuthStore()
    auth.setSession({
      userId: '90004',
      username: 'demo_head_nurse',
      roles: ['HEAD_NURSE'],
      token: 'tok-bed',
      wardIds: ['2001'],
      departmentId: '1001',
      workspace: 'INPATIENT',
    })
    routeState.query = { encounterId: '9001' }
    const liveRoute = reactive(routeState) as { query: Record<string, string> }

    const ward: Ward = {
      wardId: '2001',
      wardCode: 'W01',
      wardName: '内科一病区',
      departmentId: '1001',
      genderPolicy: 'MIXED',
      isolationSupported: false,
      status: 'ACTIVE',
    }
    const beds: BedResource[] = [
      {
        bedId: 'bed-501-01', wardId: '2001', roomId: '3001', roomNo: '501', bedCode: '501-01',
        bedType: 'STANDARD', status: 'OCCUPIED', isAddedBed: false, currentEncounterId: '9001',
      },
      {
        bedId: 'bed-502-01', wardId: '2001', roomId: '3002', roomNo: '502', bedCode: '502-01',
        bedType: 'STANDARD', status: 'OCCUPIED', isAddedBed: false, currentEncounterId: '9002',
      },
    ]
    const encounters: Encounter[] = [
      {
        encounterId: '9001', inpatientNo: 'IP-20261223-1001', applicationId: '101', patientId: '10001',
        status: 'IN_HOSPITAL', admittingDepartmentId: '1001', wardId: '2001', bedId: 'bed-501-01',
        admissionType: 'ELECTIVE', admissionDiagnosisName: '社区获得性肺炎', version: 1,
        createdAt: '2026-12-22T00:00:00Z',
      },
      {
        encounterId: '9002', inpatientNo: 'IP-20261224-1002', applicationId: '102', patientId: '10005',
        status: 'IN_HOSPITAL', admittingDepartmentId: '1001', wardId: '2001', bedId: 'bed-502-01',
        admissionType: 'ELECTIVE', admissionDiagnosisName: '慢阻肺急性加重', version: 1,
        createdAt: '2026-12-22T00:00:00Z',
      },
    ]
    vi.spyOn(configApi, 'fetchWards').mockResolvedValue([ward])
    vi.spyOn(bedApi, 'fetchWardBeds').mockResolvedValue(beds)
    vi.spyOn(encounterApi, 'fetchEncounters').mockResolvedValue({
      items: encounters, page: 1, size: 20, total: encounters.length, pages: 1,
    })

    const mounted = captureComponent(BedBoardView)
    const bindings = mounted.bindings
    await vi.waitFor(() => {
      expect(bindings.selectedEncounterId.value).toBe('9001')
      expect(bindings.selectedBed.value?.bedId).toBe('bed-501-01')
    })

    // 同页 query 切到患者 9002：不重新挂载也能切换占用床位与待分床患者
    liveRoute.query = { encounterId: '9002' }
    await nextTick()
    await vi.waitFor(() => {
      expect(bindings.selectedEncounterId.value).toBe('9002')
      expect(bindings.selectedBed.value?.bedId).toBe('bed-502-01')
      expect(bindings.targetBedId.value).toBe('bed-502-01')
    })

    // 无效 query：回退当前有效患者 9002，不白屏/不清空
    liveRoute.query = { encounterId: 'enc-not-accessible' }
    await nextTick()
    expect(bindings.selectedEncounterId.value).toBe('9002')
    expect(bindings.selectedBed.value?.bedId).toBe('bed-502-01')

    // 当前选择已失效时 query 仍无效：回退首个占用床位患者 9001
    bindings.selectedEncounterId.value = 'stale-encounter'
    liveRoute.query = { encounterId: 'another-invalid' }
    await nextTick()
    expect(bindings.selectedEncounterId.value).toBe('9001')
    expect(bindings.selectedBed.value?.bedId).toBe('bed-501-01')

    // query 被清空：保留当前有效患者 9001
    liveRoute.query = {}
    await nextTick()
    expect(bindings.selectedEncounterId.value).toBe('9001')
    expect(bindings.selectedBed.value?.bedId).toBe('bed-501-01')
    mounted.unmount()
  })

  it('recomputes fit scale when beds arrive asynchronously or switch to a multi-room ward', async () => {
    const singleBeds = [
      bedInfo({ id: 'bed-1', roomNo: '501', bedCode: '501-01', status: 'OCCUPIED' }),
      bedInfo({ id: 'bed-2', roomNo: '501', bedCode: '501-02' }),
    ]
    const dualBeds = [
      ...singleBeds,
      bedInfo({ id: 'bed-3', roomNo: '502', bedCode: '502-01' }),
      bedInfo({ id: 'bed-4', roomNo: '502', bedCode: '502-02' }),
    ]

    const mounted = mountCanvasMap({ beds: [], wardName: '内科一病区' })
    expect(() => flushRaf()).not.toThrow()

    // 模拟旧缩放滞留，异步数据到达后应重新适配
    mounted.bindings.scale.value = 1.75
    mounted.props.beds = singleBeds
    await nextTick()
    const singleFit = computeFitTransform(
      900,
      500,
      computeCadLayoutMetrics(1).worldW,
      computeCadLayoutMetrics(1).worldH,
    )
    expect(mounted.bindings.scale.value).toBeCloseTo(singleFit.scale, 5)
    expect(() => flushRaf()).not.toThrow()

    // 切换至多房病区（双翼布局）后再次自动适配
    mounted.bindings.scale.value = 1.2
    mounted.props.beds = dualBeds
    mounted.props.wardName = '外科二病区'
    await nextTick()
    const dualMetrics = computeCadLayoutMetrics(2)
    const dualFit = computeFitTransform(900, 500, dualMetrics.worldW, dualMetrics.worldH)
    expect(dualFit.scale).not.toBeCloseTo(singleFit.scale, 3)
    expect(mounted.bindings.scale.value).toBeCloseTo(dualFit.scale, 5)
    expect(() => flushRaf()).not.toThrow()
    mounted.unmount()
  })
})
