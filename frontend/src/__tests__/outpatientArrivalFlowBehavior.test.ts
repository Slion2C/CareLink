import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import {
  createRenderer,
  createSSRApp,
  defineComponent,
  h,
  ssrContextKey,
  type App,
} from 'vue'
import { renderToString } from 'vue/server-renderer'
import type { InternalAxiosRequestConfig } from 'axios'
import { ElMessage } from 'element-plus'
import { ApiError, resetApiClientForTests, http } from '../api/client'
import { InpatientErrorCode } from '../types/api'
import type { OutpatientCallQueueView, OutpatientCallView } from '../api/outpatientCall'
import * as callApi from '../api/outpatientCall'
import * as allergyApi from '../api/allergy'
import * as consultationApi from '../api/consultations'
import { useOutpatientCall } from '../composables/useOutpatientCall'
import { callDisplayPhase, formatArrivalClock } from '../components/outpatient/outpatientPanelHelpers'
import { useAuthStore } from '../stores/auth'
import OutpatientQueueSidebar from '../components/outpatient/OutpatientQueueSidebar.vue'
import OutpatientStationView from '../views/OutpatientStationView.vue'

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

function deferred<T>() {
  let resolve: (value: T) => void = () => undefined
  let reject: (reason?: unknown) => void = () => undefined
  const promise = new Promise<T>((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
}

function memoryStorage(): Storage {
  const map = new Map<string, string>()
  return {
    get length() {
      return map.size
    },
    clear() {
      map.clear()
    },
    getItem(key: string) {
      return map.has(key) ? map.get(key) ?? null : null
    },
    key(index: number) {
      return Array.from(map.keys())[index] ?? null
    },
    removeItem(key: string) {
      map.delete(key)
    },
    setItem(key: string, value: string) {
      map.set(key, String(value))
    },
  }
}

function callViewOf(overrides: Partial<OutpatientCallView> = {}): OutpatientCallView {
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
    ...overrides,
  }
}

function queueViewOf(visitDate: string, currentCall: OutpatientCallView | null): OutpatientCallQueueView {
  return {
    doctorId: '3001',
    visitDate,
    currentCall,
    waiting: [],
  }
}

function okEnvelope(config: InternalAxiosRequestConfig, data: unknown) {
  return {
    data: {
      code: 200,
      message: '成功',
      data,
      traceId: 'tr-arrival-behavior',
      timestamp: '2026-12-22T04:05:00Z',
    },
    status: 200,
    statusText: 'OK',
    headers: {},
    config,
  }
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

function createMinimalRenderer() {
  const root = hostNode('root')
  const renderer = createRenderer<HostNode, HostNode>({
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
  return { root, renderer }
}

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
      return () => h('div', { 'data-alert': attrs.type ?? '' }, typeof attrs.title === 'string' ? attrs.title : '')
    },
  }))
  app.component('ElDrawer', defineComponent({
    name: 'ElDrawer',
    inheritAttrs: false,
    setup(_, { slots }) {
      return () => h('div', { class: 'el-drawer-stub' }, slots.default?.())
    },
  }))
}

type StationBindings = Record<string, any>

function captureComponentSetup(component: unknown): { bindings: StationBindings; unmount: () => void } {
  let captured: StationBindings | null = null
  const { root, renderer } = createMinimalRenderer()
  const wrapper = defineComponent({
    setup() {
      const target = component as { setup: (props: unknown, ctx: unknown) => StationBindings }
      captured = target.setup({}, { expose: () => undefined })
      return () => h('div', 'ok')
    },
  })
  const app = renderer.createApp(wrapper)
  app.config.warnHandler = () => undefined
  app.provide(ssrContextKey, { modules: new Set<string>() })
  registerElementStubs(app)
  app.mount(root)
  return {
    bindings: captured as unknown as StationBindings,
    unmount: () => app.unmount(),
  }
}

async function renderSidebarHtml(station: ReturnType<typeof useOutpatientCall>, pinia: ReturnType<typeof createPinia>) {
  const app = createSSRApp(defineComponent({
    setup() {
      return () => h(OutpatientQueueSidebar, {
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

describe('Outpatient Arrival Flow Behavior', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
    vi.stubGlobal('sessionStorage', memoryStorage())
    routeState.query = {}
    routerMock.push.mockReset()
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
    resetApiClientForTests()
    http.defaults.adapter = undefined
  })

  it('isolates arrival markers per doctor account in sessionStorage and rejects mismatched dates', async () => {
    const storage = memoryStorage()
    vi.stubGlobal('window', { sessionStorage: storage })
    vi.stubGlobal('sessionStorage', storage)

    const station = useOutpatientCall()
    station.activeVisitDate.value = '2026-12-22'
    const call3001 = callViewOf({ doctorId: '3001', registrationId: '60001' })
    const call3004 = callViewOf({ doctorId: '3004', registrationId: '60001' })

    expect(station.confirmArrival(call3001)).toBeTruthy()
    expect(station.confirmArrival(call3004)).toBeTruthy()
    expect(station.isCallArrived(call3001)).toBe(true)
    expect(station.isCallArrived(call3004)).toBe(true)
    expect(formatArrivalClock(station.arrivalTimeOf(call3001))).toMatch(/^\d{2}:\d{2}$/)
    expect(formatArrivalClock('not-a-date')).toBe('')

    const stored = JSON.parse(storage.getItem('carelink.outpatient.arrived.v1') ?? '{}') as Record<string, string>
    expect(Object.keys(stored)).toEqual(expect.arrayContaining([
      '3001::2026-12-22::60001',
      '3004::2026-12-22::60001',
    ]))

    // 日期与当前上下文不一致时拒绝确认到达
    await expect(station.confirmArrival(callViewOf({
      doctorId: '3001',
      registrationId: '60001',
      visitDate: '2026-12-23',
    }))).resolves.toBeNull()

    // 清除一个医生的到达态不影响另一医生
    station.clearArrival(call3001)
    expect(station.isCallArrived(call3001)).toBe(false)
    expect(station.isCallArrived(call3004)).toBe(true)

    const restored = useOutpatientCall()
    expect(restored.isCallArrived(call3001)).toBe(false)
    expect(restored.isCallArrived(call3004)).toBe(true)
    expect(restored.arrivalTimeOf(call3004)).toBeTruthy()
    station.dispose()
    restored.dispose()
  })

  it('prevents a late completeVisit from an old visit date overwriting the new date queue', async () => {
    const completeGate = deferred<OutpatientCallView>()
    const viewA = callViewOf({ registrationId: '60001', visitDate: '2026-12-21' })
    const viewB = callViewOf({ registrationId: '60002', visitDate: '2026-12-22', queueNo: 2 })
    http.defaults.adapter = async (config) => {
      const method = (config.method ?? 'get').toUpperCase()
      const path = config.url ?? ''
      if (method === 'GET' && path.endsWith('/outpatient-visits/call-queue')) {
        const visitDate = String((config.params as { visitDate?: string } | undefined)?.visitDate ?? '2026-12-21')
        return okEnvelope(config, queueViewOf(visitDate, visitDate === '2026-12-21' ? viewA : viewB))
      }
      if (method === 'POST' && path.endsWith('/outpatient-visits/60001/complete')) {
        const view = await completeGate.promise
        return okEnvelope(config, view)
      }
      throw new Error('Unexpected request ' + method + ' ' + path)
    }

    const station = useOutpatientCall()
    await station.loadQueue('2026-12-21')
    station.confirmArrival(viewA)
    expect(station.isCallArrived(viewA)).toBe(true)

    const pending = station.completeVisit('60001', '3001')
    await station.loadQueue('2026-12-22')
    station.confirmArrival(viewB)
    expect(station.isCallArrived(viewB)).toBe(true)

    completeGate.resolve({ ...viewA, status: 'VISITED' })
    const result = await pending
    expect(result?.status).toBe('VISITED')
    expect(station.queue.value?.visitDate).toBe('2026-12-22')
    expect(station.queue.value?.currentCall?.registrationId).toBe('60002')
    expect(station.isCallArrived(viewB)).toBe(true)
    expect(station.arrivedMap.value['3001::2026-12-21::60001']).toBeUndefined()
    station.dispose()
  })

  it('renders calling and arrived button states with matching tone classes', async () => {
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
    const call = callViewOf({ registrationId: '60001', visitDate: '2026-12-22', callCount: 1 })
    const station = useOutpatientCall()
    station.activeVisitDate.value = '2026-12-22'
    station.queue.value = queueViewOf('2026-12-22', call)

    const callingHtml = await renderSidebarHtml(station, pinia)
    expect(callDisplayPhase(call, false).phase).toBe('CALLING')
    expect(callingHtml).toContain('呼叫中')
    expect(callingHtml).toContain('确认患者到达')
    expect(callingHtml).toContain('重呼')
    expect(callingHtml).toContain('过号')
    expect(callingHtml).not.toContain('完成接诊')
    expect(callingHtml).toMatch(/class="[^"]*calling[^"]*live-dot[^"]*"/)

    station.confirmArrival(call)
    const arrivedHtml = await renderSidebarHtml(station, pinia)
    expect(callDisplayPhase(call, true).phase).toBe('ARRIVED')
    expect(arrivedHtml).toContain('已到诊')
    expect(arrivedHtml).toContain('完成接诊')
    expect(arrivedHtml).toContain('过号')
    expect(arrivedHtml).not.toContain('确认患者到达')
    expect(arrivedHtml).not.toContain('重呼')
    expect(arrivedHtml).toMatch(/class="[^"]*arrived[^"]*live-dot[^"]*"/)
    station.dispose()
  })

  it('confirms arrival, swaps header/stepper state, and silently clears missing draft 404', async () => {
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-op',
      workspace: 'OUTPATIENT',
    })
    routeState.query = { registrationId: '60001', patientId: '10001' }

    const currentCall = callViewOf({ registrationId: '60001', patientId: '10001', visitDate: '2026-12-22' })
    const queueSpy = vi.spyOn(callApi, 'getOutpatientCallQueue').mockImplementation(async (visitDate) => {
      const date = visitDate ?? '2026-12-22'
      return queueViewOf(date, { ...currentCall, visitDate: date })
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
    const errorSpy = vi.spyOn(ElMessage, 'error')
      .mockImplementation((() => undefined) as never)
    const fetchSpy = vi.spyOn(consultationApi, 'fetchOutpatientConsultation')
      .mockRejectedValue(new ApiError({
        code: InpatientErrorCode.NOT_FOUND,
        message: '问诊草稿不存在',
        traceId: 'tr-404',
        timestamp: '2026-12-22T04:05:00Z',
      }))

    const mounted = captureComponentSetup(OutpatientStationView)
    const bindings = mounted.bindings
    await bindings.callStation.loadQueue('2026-12-22')
    expect(queueSpy).toHaveBeenCalled()
    expect(bindings.selectedCallPhase.value.phase).toBe('CALLING')
    expect(bindings.selectedHeaderStatusText.value).toContain('呼叫中')
    expect(bindings.step1Done.value).toBe(false)

    await bindings.confirmSelectedArrival()

    expect(bindings.callStation.isCallArrived(currentCall)).toBe(true)
    expect(bindings.selectedCallPhase.value.phase).toBe('ARRIVED')
    expect(bindings.selectedHeaderStatusText.value).toContain('已到诊')
    expect(bindings.selectedHeaderStatusText.value).toContain('接诊中')
    expect(bindings.step1Done.value).toBe(true)
    expect(bindings.activeStep.value).toBe('consultation')
    expect(fetchSpy).toHaveBeenCalledWith('60001')
    expect(bindings.consultationStation.errorMessage.value).toBe('')
    expect(bindings.consultationStation.current.value).toBeNull()
    expect(errorSpy).not.toHaveBeenCalled()

    mounted.unmount()
  })

  it('keeps consultation draft error visible for non-404 failures after confirming arrival', async () => {
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-op',
      workspace: 'OUTPATIENT',
    })
    routeState.query = { registrationId: '60001', patientId: '10001' }

    const currentCall = callViewOf({ registrationId: '60001', patientId: '10001', visitDate: '2026-12-22' })
    vi.spyOn(callApi, 'getOutpatientCallQueue').mockImplementation(async (visitDate) => {
      const date = visitDate ?? '2026-12-22'
      return queueViewOf(date, { ...currentCall, visitDate: date })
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
    const errorSpy = vi.spyOn(ElMessage, 'error')
      .mockImplementation((() => undefined) as never)
    const fetchSpy = vi.spyOn(consultationApi, 'fetchOutpatientConsultation')
      .mockRejectedValue(new ApiError({
        code: 500,
        message: '问诊服务暂不可用',
        traceId: 'tr-500',
        timestamp: '2026-12-22T04:05:00Z',
      }))

    const mounted = captureComponentSetup(OutpatientStationView)
    const bindings = mounted.bindings
    await bindings.callStation.loadQueue('2026-12-22')
    await bindings.confirmSelectedArrival()

    expect(fetchSpy).toHaveBeenCalledWith('60001')
    expect(bindings.consultationStation.errorMessage.value).toBe('问诊服务暂不可用')
    expect(bindings.consultationStation.current.value).toBeNull()
    expect(errorSpy).toHaveBeenCalledWith('问诊服务暂不可用')

    mounted.unmount()
  })
})
