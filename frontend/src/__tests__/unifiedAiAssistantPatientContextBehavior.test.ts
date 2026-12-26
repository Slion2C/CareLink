import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createRenderer, defineComponent, h, nextTick, ssrContextKey, watch, type App } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import * as clientApi from '../api/client'
import * as emrApi from '../api/emr'
import type { EmrPatientBox } from '../api/emr'
import { useAuthStore } from '../stores/auth'
import UnifiedAiAssistant from '../components/UnifiedAiAssistant.vue'

const routerMock = vi.hoisted(() => ({ push: vi.fn() }))

vi.mock('vue-router', () => ({
  useRouter: () => routerMock,
}))

function memoryStorage() {
  const data = new Map<string, string>()
  return {
    getItem: (key: string) => data.get(key) ?? null,
    setItem: (key: string, value: string) => { data.set(key, String(value)) },
    removeItem: (key: string) => { data.delete(key) },
    clear: () => { data.clear() },
  }
}

function patientOf(overrides: Partial<EmrPatientBox> = {}): EmrPatientBox {
  return {
    patientId: '10001',
    patientName: '张心远',
    encounterId: 'E1',
    inpatientNo: 'IP-20261223-1001',
    wardId: 'W01',
    bedId: '1',
    admissionDiagnosisName: '社区获得性肺炎',
    admissionTime: '2026-12-22T01:00:00Z',
    status: 'IN_HOSPITAL',
    allergyStatus: 'NONE_KNOWN',
    recordCount: 3,
    latestRecordDate: '2026-12-23',
    latestRecordTitle: '日常病程记录',
    latestRecordStatus: 'DRAFT',
    latestRecordEmrCategory: 'INPATIENT',
    ...overrides,
  }
}

interface HostNode {
  children: HostNode[]
  parent?: HostNode | null
}

function hostNode(): HostNode {
  return { children: [], parent: null }
}

const minimalRenderer = createRenderer<HostNode, HostNode>({
  patchProp() {},
  insert(child, parent) {
    child.parent = parent
    parent.children.push(child)
  },
  remove(child) {
    if (!child.parent) return
    const index = child.parent.children.indexOf(child)
    if (index >= 0) child.parent.children.splice(index, 1)
    child.parent = null
  },
  createElement() { return hostNode() },
  createText() { return hostNode() },
  createComment() { return hostNode() },
  setText() {},
  setElementText() {},
  parentNode(node) { return node.parent ?? null },
  nextSibling() { return null },
})

function captureAssistant() {
  let captured: Record<string, any> | null = null
  const wrapper = defineComponent({
    setup() {
      const target = UnifiedAiAssistant as unknown as {
        setup: (props: unknown, ctx: unknown) => Record<string, any>
      }
      captured = target.setup({}, { expose: () => undefined })
      return () => h('div', 'ok')
    },
  })
  const app: App = minimalRenderer.createApp(wrapper)
  app.config.warnHandler = () => undefined
  app.provide(ssrContextKey, { modules: new Set<string>() })
  app.mount(hostNode())
  return {
    bindings: captured as unknown as Record<string, any>,
    unmount: () => app.unmount(),
  }
}

function installDragEnv(width: number, height: number) {
  const handlers: Record<string, (event: any) => void> = {}
  const fakeWindow = {
    innerWidth: width,
    innerHeight: height,
    addEventListener: vi.fn((type: string, fn: (event: any) => void) => {
      handlers[type] = fn
    }),
    removeEventListener: vi.fn((type: string) => {
      delete handlers[type]
    }),
  }
  vi.stubGlobal('window', fakeWindow)
  return { fakeWindow, handlers }
}

function deferred<T>() {
  let resolve: (value: T) => void = () => undefined
  const promise = new Promise<T>((done) => { resolve = done })
  return { promise, resolve }
}

describe('Unified AI Assistant patient context behavior', () => {
  let storage: ReturnType<typeof memoryStorage>

  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
    routerMock.push.mockClear()
    storage = memoryStorage()
    vi.stubGlobal('sessionStorage', storage)
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_user',
      roles: ['ATTENDING'],
      token: 'tok-assistant',
      wardIds: ['W01'],
      departmentId: '1001',
      workspace: 'INPATIENT',
    })
    vi.spyOn(emrApi, 'fetchEmrPatients').mockResolvedValue([patientOf()])
    vi.spyOn(clientApi, 'apiGet').mockResolvedValue([])
    vi.spyOn(clientApi, 'apiStream').mockImplementation(async (_url, _body, onEvent) => {
      onEvent('done', {
        reply: 'ok',
        history: [
          { role: 'user', text: 'q' },
          { role: 'assistant', text: 'ok' },
        ],
        sessionId: 'SESSION-1',
      })
    })
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  it('clears stale sessionStorage encounterId when it is not in the accessible patient list', async () => {
    storage.setItem('ai-assistant-patient', 'E-STALE')
    const { bindings, unmount } = captureAssistant()
    expect(bindings.selectedEncounterId.value).toBe('E-STALE')
    await bindings.loadPatients()
    expect(bindings.selectedEncounterId.value).toBe('')
    expect(storage.getItem('ai-assistant-patient')).toBeNull()
    unmount()
  })

  it('switching patient starts a fresh session and clears previous turns and persisted session id', () => {
    const { bindings, unmount } = captureAssistant()
    bindings.turns.value = [{ role: 'assistant', text: '旧患者回答' }]
    bindings.sessionId.value = 'OLD-SESSION'
    bindings.loading.value = true
    storage.setItem('ai-assistant-session', 'OLD-SESSION')

    bindings.onPatientChange('E1')
    expect(bindings.selectedEncounterId.value).toBe('E1')
    expect(storage.getItem('ai-assistant-patient')).toBe('E1')
    expect(storage.getItem('ai-assistant-session')).toBeNull()
    expect(bindings.turns.value).toEqual([])
    expect(bindings.sessionId.value).toBe('')
    expect(bindings.loading.value).toBe(false)

    bindings.turns.value = [{ role: 'user', text: 'E1 提问' }]
    bindings.sessionId.value = 'E1-SESSION'
    bindings.onPatientChange('E2')
    expect(bindings.selectedEncounterId.value).toBe('E2')
    expect(bindings.turns.value).toEqual([])
    expect(bindings.sessionId.value).toBe('')
    expect(storage.getItem('ai-assistant-session')).toBeNull()
    unmount()
  })

  it('sends selected encounterId in the assistant chat request body', async () => {
    const { bindings, unmount } = captureAssistant()
    bindings.selectedEncounterId.value = 'E1'
    bindings.input.value = '查看患者信息'
    await bindings.send()
    const postSpy = clientApi.apiStream as unknown as ReturnType<typeof vi.fn>
    const call = postSpy.mock.calls.find(([url]) => url === '/ai/assistant/chat/stream')
    expect(call).toBeTruthy()
    expect(call?.[1]).toMatchObject({ message: '查看患者信息', encounterId: 'E1' })
    unmount()
  })

  it('navigates to patient context pages with selected encounterId query for AI navigate', async () => {
    const navigateFor = (message: string, target: string, extra: Record<string, any> = {}) => {
      vi.spyOn(clientApi, 'apiStream').mockImplementation(async (_url, _body, onEvent) => {
        onEvent('done', {
          reply: 'ok',
          history: [
            { role: 'user', text: message },
            { role: 'assistant', text: 'ok' },
          ],
          sessionId: 'SESSION-NAV',
          navigateTo: target,
          ...extra,
        })
      })
    }
    const { bindings, unmount } = captureAssistant()
    bindings.selectedEncounterId.value = 'E1'

    navigateFor('帮我跳转到他的过往史', '/emr')
    bindings.input.value = '帮我跳转到他的过往史'
    await bindings.send()
    expect(routerMock.push).toHaveBeenLastCalledWith('/emr?encounterId=E1')

    for (const target of ['/orders', '/beds', '/discharge']) {
      navigateFor(`跳转 ${target}`, target)
      bindings.input.value = `跳转 ${target}`
      await bindings.send()
      expect(routerMock.push).toHaveBeenLastCalledWith(`${target}?encounterId=E1`)
    }

    // 非患者上下文页面不带 encounterId
    navigateFor('回首页', '/')
    bindings.input.value = '回首页'
    await bindings.send()
    expect(routerMock.push).toHaveBeenLastCalledWith('/')

    // 未选中患者时不带 encounterId
    bindings.onPatientChange('')
    navigateFor('打开病历', '/emr')
    bindings.input.value = '打开病历'
    await bindings.send()
    expect(routerMock.push).toHaveBeenLastCalledWith('/emr')
    unmount()
  })

  it('updates selected encounter from done reply before building navigate query', async () => {
    vi.spyOn(emrApi, 'fetchEmrPatients').mockResolvedValue([
      patientOf(),
      patientOf({ patientId: '10005', patientName: '周过敏', encounterId: 'E2', inpatientNo: 'IP-20261224-1002' }),
    ])
    vi.spyOn(clientApi, 'apiStream').mockImplementation(async (_url, _body, onEvent) => {
      onEvent('done', {
        reply: 'ok',
        history: [
          { role: 'user', text: '患者10005的过往史' },
          { role: 'assistant', text: 'ok' },
        ],
        sessionId: 'SESSION-NAV-E2',
        navigateTo: '/emr',
        encounterId: 'E2',
      })
    })
    const { bindings, unmount } = captureAssistant()
    await bindings.loadPatients()
    expect(bindings.selectedEncounterId.value).toBe('')
    bindings.input.value = '患者10005的过往史'
    await bindings.send()
    expect(bindings.selectedEncounterId.value).toBe('E2')
    expect(routerMock.push).toHaveBeenLastCalledWith('/emr?encounterId=E2')
    unmount()
  })

  it('toggles expanded floating window state and persists preference', () => {
    storage.setItem('ai-assistant-expanded', '1')
    const { bindings, unmount } = captureAssistant()
    expect(bindings.expanded.value).toBe(true)
    bindings.toggleExpanded()
    expect(bindings.expanded.value).toBe(false)
    expect(storage.getItem('ai-assistant-expanded')).toBe('0')
    bindings.toggleExpanded()
    expect(bindings.expanded.value).toBe(true)
    expect(storage.getItem('ai-assistant-expanded')).toBe('1')
    unmount()
  })

  it('drags the floating panel by its header within viewport bounds and persists position', () => {
    const { handlers } = installDragEnv(1280, 800)
    const { bindings, unmount } = captureAssistant()
    expect(bindings.panelPosition.value).toBeNull()
    expect(bindings.panelStyle.value).toEqual({})
    bindings.panelRef.value = {
      getBoundingClientRect: () => ({ left: 736, top: 16, width: 520, height: 760 }),
    }
    const start = {
      button: 0,
      clientX: 800,
      clientY: 40,
      pointerId: 1,
      target: { closest: () => null },
      preventDefault: vi.fn(),
    }
    bindings.onDragStart(start)
    expect(start.preventDefault).toHaveBeenCalled()
    expect(typeof handlers.pointermove).toBe('function')

    handlers.pointermove({ clientX: 300, clientY: 50, pointerId: 1 })
    expect(bindings.panelPosition.value).toEqual({ left: 236, top: 26 })
    expect(JSON.parse(storage.getItem('ai-assistant-position') || '{}')).toEqual({ left: 236, top: 26 })
    expect(bindings.panelStyle.value).toMatchObject({
      left: '236px',
      top: '26px',
      right: 'auto',
      bottom: 'auto',
    })

    handlers.pointermove({ clientX: -5000, clientY: -5000, pointerId: 1 })
    expect(bindings.panelPosition.value).toEqual({ left: 0, top: 0 })
    handlers.pointermove({ clientX: 5000, clientY: 5000, pointerId: 1 })
    expect(bindings.panelPosition.value).toEqual({ left: 760, top: 40 })

    handlers.pointerup({ pointerId: 1 })
    expect(handlers.pointermove).toBeUndefined()
    expect(handlers.pointerup).toBeUndefined()

    bindings.resetPanelPosition()
    expect(bindings.panelPosition.value).toBeNull()
    expect(bindings.panelStyle.value).toEqual({})
    expect(storage.getItem('ai-assistant-position')).toBeNull()
    unmount()
  })

  it('restores persisted drag position and ignores invalid stored positions', () => {
    storage.setItem('ai-assistant-position', JSON.stringify({ left: 120, top: 64 }))
    const first = captureAssistant()
    expect(first.bindings.panelPosition.value).toEqual({ left: 120, top: 64 })
    expect(first.bindings.panelStyle.value).toMatchObject({ left: '120px', top: '64px' })
    first.unmount()

    storage.setItem('ai-assistant-position', '{bad json')
    const second = captureAssistant()
    expect(second.bindings.panelPosition.value).toBeNull()
    expect(second.bindings.panelStyle.value).toEqual({})
    second.unmount()
  })

  it('ignores drag starts from header controls and on narrow viewports', () => {
    const { handlers } = installDragEnv(1280, 800)
    const { bindings, unmount } = captureAssistant()
    bindings.panelRef.value = {
      getBoundingClientRect: () => ({ left: 736, top: 16, width: 520, height: 760 }),
    }
    const controlEvent = {
      button: 0,
      clientX: 900,
      clientY: 40,
      pointerId: 1,
      target: { closest: (selector: string) => (selector.includes('button') ? {} : null) },
      preventDefault: vi.fn(),
    }
    bindings.onDragStart(controlEvent)
    expect(controlEvent.preventDefault).not.toHaveBeenCalled()
    expect(handlers.pointermove).toBeUndefined()

    const narrow = installDragEnv(390, 844)
    const headerEvent = {
      button: 0,
      clientX: 200,
      clientY: 40,
      pointerId: 1,
      target: { closest: () => null },
      preventDefault: vi.fn(),
    }
    bindings.onDragStart(headerEvent)
    expect(headerEvent.preventDefault).not.toHaveBeenCalled()
    expect(narrow.handlers.pointermove).toBeUndefined()
    expect(bindings.panelPosition.value).toBeNull()
    unmount()
  })

  it('clamps dragged position back into viewport when expanding the panel', () => {
    installDragEnv(1280, 800)
    storage.setItem('ai-assistant-position', JSON.stringify({ left: 700, top: 40 }))
    const { bindings, unmount } = captureAssistant()
    expect(bindings.panelPosition.value).toEqual({ left: 700, top: 40 })
    bindings.expanded.value = false
    bindings.toggleExpanded()
    expect(bindings.expanded.value).toBe(true)
    expect(bindings.panelPosition.value).toEqual({ left: 240, top: 40 })
    unmount()
  })

  it('drops a slow response from the previous patient after switching patients', async () => {
    const slow = deferred<any>()
    vi.spyOn(clientApi, 'apiStream').mockImplementation(async (_url, _body, onEvent) => {
      const data = await slow.promise
      onEvent('done', data)
    })
    const { bindings, unmount } = captureAssistant()
    bindings.selectedEncounterId.value = 'E1'
    bindings.input.value = '旧患者问题'
    const pending = bindings.send()
    bindings.onPatientChange('E2')
    slow.resolve({
      reply: '旧患者回答',
      history: [
        { role: 'user', text: '旧患者问题' },
        { role: 'assistant', text: '旧患者回答' },
      ],
      sessionId: 'OLD-PATIENT-SESSION',
      navigateTo: '/emr',
    })
    await pending
    expect(bindings.selectedEncounterId.value).toBe('E2')
    expect(bindings.turns.value).toEqual([])
    expect(bindings.sessionId.value).toBe('')
    expect(bindings.loading.value).toBe(false)
    expect(storage.getItem('ai-assistant-session')).toBeNull()
    unmount()
  })

  it('updates the live assistant turn reactively on step/token events before done, then replaces with final history', async () => {
    const gate = deferred<void>()
    const firstEventsApplied = deferred<void>()
    const streamedStep = {
      tool: 'patient_info', argsSummary: '', resultSummary: '患者 10001 信息', durationMs: 1200,
    }
    const finalData = {
      reply: '第一段第二段',
      toolUsed: 'patient_info',
      history: [
        { role: 'user', text: '查看患者信息' },
        { role: 'assistant', text: '第一段第二段' },
      ],
      sessionId: 'SESSION-STREAM',
      steps: [streamedStep],
    }
    vi.spyOn(clientApi, 'apiStream').mockImplementation(async (_url, _body, onEvent) => {
      onEvent('step', { step: streamedStep })
      onEvent('token', { delta: '第一段' })
      firstEventsApplied.resolve()
      await gate.promise
      onEvent('token', { delta: '第二段' })
      onEvent('done', finalData)
    })
    const { bindings, unmount } = captureAssistant()
    const observed: Array<{ text: string; steps: number }> = []
    watch(
      () => {
        const list = bindings.turns.value
        const last = list[list.length - 1]
        return last ? `${last.role}|${last.text}|${(last.steps || []).length}` : ''
      },
      (value: string) => {
        const [role, text, steps] = String(value).split('|')
        if (role === 'assistant') observed.push({ text, steps: Number(steps) })
      },
      { flush: 'sync' },
    )
    bindings.input.value = '查看患者信息'
    const pending = bindings.send()
    await firstEventsApplied.promise
    await nextTick()
    // done 之前：step 与 token 事件必须已经触发响应式更新
    expect(bindings.loading.value).toBe(true)
    expect(observed).toContainEqual({ text: '', steps: 1 })
    expect(observed).toContainEqual({ text: '第一段', steps: 1 })
    gate.resolve()
    await pending
    await nextTick()
    expect(observed).toContainEqual({ text: '第一段第二段', steps: 1 })
    expect(bindings.turns.value).toEqual([
      { role: 'user', text: '查看患者信息' },
      { role: 'assistant', text: '第一段第二段', steps: [streamedStep] },
    ])
    expect(bindings.loading.value).toBe(false)
    unmount()
  })

  it('normalizes numeric encounter ids so selection state matches options and storage', async () => {
    vi.spyOn(emrApi, 'fetchEmrPatients').mockResolvedValue([
      patientOf({ encounterId: 12345 as unknown as string, patientId: 10001 as unknown as string }),
    ])
    const { bindings, unmount } = captureAssistant()
    await bindings.loadPatients()
    expect(bindings.patients.value[0].encounterId).toBe('12345')
    bindings.onPatientChange(12345)
    expect(bindings.selectedEncounterId.value).toBe('12345')
    expect(bindings.selectedPatient.value?.encounterId).toBe('12345')
    expect(storage.getItem('ai-assistant-patient')).toBe('12345')
    // update:model-value + change 同值二次触发不重置会话
    bindings.turns.value = [{ role: 'user', text: '已选患者提问' }]
    bindings.sessionId.value = 'S1'
    bindings.onPatientChange('12345')
    expect(bindings.turns.value).toHaveLength(1)
    expect(bindings.sessionId.value).toBe('S1')
    unmount()
  })

  it('reloads patients when dropdown opens and stale load does not clear fresh selection', async () => {
    const slow = deferred<EmrPatientBox[]>()
    const spy = vi.spyOn(emrApi, 'fetchEmrPatients')
      .mockImplementationOnce(() => slow.promise)
      .mockResolvedValueOnce([patientOf(), patientOf({
        patientId: '10005', patientName: '新入院', encounterId: 'E-NEW', inpatientNo: 'IP-NEW',
      })])
    const { bindings, unmount } = captureAssistant()
    // 挂载时的首次 loadPatients 即慢请求（stale），展开下拉触发第二次刷新
    bindings.onPatientDropdownVisible(true)
    await vi.waitFor(() => expect(bindings.patients.value).toHaveLength(2))
    bindings.onPatientChange('E-NEW')
    expect(bindings.selectedPatient.value?.patientName).toBe('新入院')
    slow.resolve([patientOf()])
    await nextTick()
    await Promise.resolve()
    expect(bindings.patients.value).toHaveLength(2)
    expect(bindings.selectedEncounterId.value).toBe('E-NEW')
    expect(spy).toHaveBeenCalledTimes(2)
    unmount()
  })
})
