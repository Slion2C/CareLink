import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createRenderer, defineComponent, h, nextTick, ssrContextKey, type App } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import * as clientApi from '../api/client'
import * as emrApi from '../api/emr'
import { useAuthStore } from '../stores/auth'
import UnifiedAiAssistant from '../components/UnifiedAiAssistant.vue'

const routerMock = vi.hoisted(() => ({
  push: vi.fn(),
  currentRoute: { value: { path: '/' } },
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

describe('Personal Agent EMR draft confirm & navigation completion UX contract', () => {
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
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-emr-draft',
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

  it('auto-collapses expanded floating panel after AI navigation so target page is not blocked', async () => {
    storage.setItem('ai-assistant-open', '1')
    storage.setItem('ai-assistant-expanded', '1')
    vi.spyOn(clientApi, 'apiStream').mockImplementation(async (_url, _body, onEvent) => {
      onEvent('done', {
        reply: '已为你打开电子病历，请直接在该页面继续操作。',
        history: [
          { role: 'user', text: '打开电子病历' },
          { role: 'assistant', text: '已为你打开电子病历，请直接在该页面继续操作。' },
        ],
        sessionId: 'S-NAV-1',
        navigateTo: '/emr',
      })
    })

    const { bindings, unmount } = captureAssistant()
    await nextTick()
    expect(bindings.open.value).toBe(true)
    expect(bindings.expanded.value).toBe(true)

    await bindings.send('打开电子病历')

    expect(routerMock.push).toHaveBeenLastCalledWith('/emr')
    expect(bindings.expanded.value).toBe(false)
    unmount()
  })

  it('prefills editable EMR draft into confirmReason and offers direct jump action after confirm', async () => {
    vi.spyOn(clientApi, 'apiStream').mockImplementation(async (_url, _body, onEvent) => {
      onEvent('done', {
        reply: '已整理病历草稿，请在下方审阅并确认写入。',
        history: [
          { role: 'user', text: '把病情好转写进病历里面' },
          { role: 'assistant', text: '已整理病历草稿，请在下方审阅并确认写入。' },
        ],
        sessionId: 'S-DRAFT-1',
        action: {
          type: 'prefill',
          navigateTo: '/emr',
          label: '前往电子病历页',
          payload: {
            form: 'emr-draft',
            encounterId: 'E1',
            recordType: 'DAILY_COURSE',
            title: '日常病程记录（2026-12-25）',
            draftContent: '患者自诉病情明显好转。',
          },
          confirmToken: 'tok-emr-draft-1',
          confirmSummary: '为当前患者创建日常病程记录草稿',
        },
      })
    })
    const postSpy = vi.spyOn(clientApi, 'apiPost').mockResolvedValue({
      ok: true,
      message: '已创建病历草稿（状态：草稿，未自动签名）。',
      navigateTo: '/emr?encounterId=E1&recordId=R99',
      actionLabel: '打开刚创建的病历草稿',
    })

    const { bindings, unmount } = captureAssistant()
    await nextTick()
    await bindings.send('把病情好转写进病历里面')

    expect(bindings.pendingAction.value?.confirmToken).toBe('tok-emr-draft-1')
    expect(bindings.confirmReason.value).toBe('患者自诉病情明显好转。')

    bindings.confirmReason.value = '患者自诉症状明显好转，继续观察。'
    await bindings.confirmInChat()

    expect(postSpy).toHaveBeenCalledWith('/ai/assistant/action/confirm', {
      token: 'tok-emr-draft-1',
      reason: '患者自诉症状明显好转，继续观察。',
    }, expect.stringMatching(/^asst[0-9a-z]+$/))
    expect(bindings.pendingAction.value?.navigateTo).toBe('/emr?encounterId=E1&recordId=R99')
    expect(bindings.pendingAction.value?.label).toBe('打开刚创建的病历草稿')
    unmount()
  })
})
