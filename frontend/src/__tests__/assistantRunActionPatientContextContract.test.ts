import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createRenderer, defineComponent, h, nextTick, ssrContextKey, type App } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import * as clientApi from '../api/client'
import * as emrApi from '../api/emr'
import { useAuthStore } from '../stores/auth'
import UnifiedAiAssistant from '../components/UnifiedAiAssistant.vue'

const routerMock = vi.hoisted(() => ({
  push: vi.fn(),
  currentRoute: { value: { path: '/emr', fullPath: '/emr?encounterId=OLD-E' } },
}))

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

describe('Personal Agent runAction patient context navigation & Chinese draft label contract', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
    routerMock.push.mockClear()
    routerMock.currentRoute.value = { path: '/emr', fullPath: '/emr?encounterId=OLD-E' }
    vi.stubGlobal('sessionStorage', memoryStorage())
    vi.stubGlobal('window', {
      innerWidth: 1280,
      innerHeight: 800,
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
      dispatchEvent: vi.fn(),
    })
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-nav-fix',
      wardIds: ['W01'],
      departmentId: '1001',
      workspace: 'INPATIENT',
    })
    vi.spyOn(emrApi, 'fetchEmrPatients').mockResolvedValue([])
    vi.spyOn(clientApi, 'apiGet').mockResolvedValue([])
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  it('appends encounterId query when clicking Go to EMR page in runAction even if already on /emr', async () => {
    const { bindings, unmount } = captureAssistant()
    await nextTick()

    bindings.selectedEncounterId.value = 'E-ZHANG'
    bindings.pendingAction.value = {
      type: 'prefill',
      navigateTo: '/emr',
      label: '前往电子病历页',
      payload: {
        form: 'emr-draft',
        encounterId: 'E-ZHANG',
        recordType: 'DAILY_COURSE',
      },
      confirmToken: 'tok-1',
    }

    await bindings.runAction()
    expect(routerMock.push).toHaveBeenCalledWith('/emr?encounterId=E-ZHANG')
    unmount()
  })

  it('uses Chinese labelOf for draft recordType in UnifiedAiAssistant template', () => {
    const src = readFileSync(resolve(__dirname, '../components/UnifiedAiAssistant.vue'), 'utf8')
    expect(src).toContain("labelOf(pendingAction.payload.recordType || 'DAILY_COURSE')")
  })
})
