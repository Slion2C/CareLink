import { afterEach, beforeEach, describe, expect, it, vi, type MockInstance } from 'vitest'
import { createRenderer, defineComponent, h, nextTick, ssrContextKey, type App } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import * as clientApi from '../api/client'
import * as emrApi from '../api/emr'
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

describe('UnifiedAiAssistant outpatient workstation isolation contract', () => {
  let storage: ReturnType<typeof memoryStorage>
  let fetchPatientsSpy: MockInstance<typeof emrApi.fetchEmrPatients>
  let streamSpy: MockInstance<typeof clientApi.apiStream>

  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
    routerMock.push.mockClear()
    storage = memoryStorage()
    vi.stubGlobal('sessionStorage', storage)
    fetchPatientsSpy = vi.spyOn(emrApi, 'fetchEmrPatients').mockResolvedValue([])
    vi.spyOn(clientApi, 'apiGet').mockResolvedValue([])
    streamSpy = vi.spyOn(clientApi, 'apiStream').mockImplementation(async (_url, _body, onEvent) => {
      onEvent('done', {
        reply: '门诊规范回答',
        history: [
          { role: 'user', text: '查询青霉素交叉过敏规范' },
          { role: 'assistant', text: '门诊规范回答' },
        ],
        sessionId: 'OP-SESSION-1',
      })
    })
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  it('does not fetch inpatient patients or send encounterId in OUTPATIENT workspace', async () => {
    storage.setItem('ai-assistant-patient', 'E-INPATIENT-LEAK')
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-outpatient',
      wardIds: [],
      departmentId: '1001',
      workspace: 'OUTPATIENT',
    })

    const { bindings, unmount } = captureAssistant()
    await nextTick()
    await Promise.resolve()

    expect(fetchPatientsSpy).not.toHaveBeenCalled()
    expect(bindings.patients.value).toEqual([])
    expect(bindings.selectedEncounterId.value).toBe('')

    await bindings.send('查询青霉素交叉过敏规范')
    expect(streamSpy).toHaveBeenCalledTimes(1)
    const sentBody = streamSpy.mock.calls[0]?.[1] as Record<string, unknown>
    expect(sentBody.encounterId).toBeUndefined()
    expect(sentBody.wardId).toBeUndefined()

    unmount()
  })

  it('still fetches inpatient patients normally in INPATIENT workspace', async () => {
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-inpatient',
      wardIds: ['W01'],
      departmentId: '1001',
      workspace: 'INPATIENT',
    })

    const { unmount } = captureAssistant()
    await nextTick()
    await Promise.resolve()

    expect(fetchPatientsSpy).toHaveBeenCalledTimes(1)
    unmount()
  })
})
