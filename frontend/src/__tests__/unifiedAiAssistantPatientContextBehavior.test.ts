import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createRenderer, defineComponent, h, ssrContextKey, type App } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import * as clientApi from '../api/client'
import * as emrApi from '../api/emr'
import type { EmrPatientBox } from '../api/emr'
import { useAuthStore } from '../stores/auth'
import UnifiedAiAssistant from '../components/UnifiedAiAssistant.vue'

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: vi.fn() }),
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
    inpatientNo: 'IP-DEMO-001',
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
    vi.spyOn(clientApi, 'apiPost').mockResolvedValue({
      reply: 'ok',
      history: [
        { role: 'user', text: 'q' },
        { role: 'assistant', text: 'ok' },
      ],
      sessionId: 'SESSION-1',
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
    const postSpy = clientApi.apiPost as unknown as ReturnType<typeof vi.fn>
    const call = postSpy.mock.calls.find(([url]) => url === '/ai/assistant/chat')
    expect(call).toBeTruthy()
    expect(call?.[1]).toMatchObject({ message: '查看患者信息', encounterId: 'E1' })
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

  it('drops a slow response from the previous patient after switching patients', async () => {
    const slow = deferred<any>()
    vi.spyOn(clientApi, 'apiPost').mockReturnValue(slow.promise as any)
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
})
