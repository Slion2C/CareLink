import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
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

function patientOf(overrides: Record<string, unknown> = {}) {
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
  } as any
}

describe('Personal Agent Batch 2 behavior regressions', () => {
  let apiGetSpy: any
  let apiStreamSpy: any

  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
    routerMock.push.mockClear()
    vi.stubGlobal('sessionStorage', memoryStorage())
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-batch2',
      wardIds: ['W01'],
      departmentId: '1001',
      workspace: 'INPATIENT',
    })
    vi.spyOn(emrApi, 'fetchEmrPatients').mockResolvedValue([
      patientOf(),
      patientOf({ patientId: '10005', patientName: '周过敏', encounterId: 'E2', inpatientNo: 'IP-20261224-1002' }),
    ])
    apiGetSpy = vi.spyOn(clientApi, 'apiGet').mockResolvedValue([])
    apiStreamSpy = vi.spyOn(clientApi, 'apiStream').mockImplementation(async (_url: string, body: unknown, onEvent: (event: string, data: unknown) => void) => {
      const message = String((body as { message?: string }).message ?? '')
      onEvent('done', {
        reply: `回答：${message}`,
        history: [
          { role: 'user', text: message },
          { role: 'assistant', text: `回答：${message}` },
        ],
        sessionId: 'SESSION-BEHAVIOR',
      })
    })
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  it('resets loading after backend auto-fills encounterId and allows a second send', async () => {
    apiStreamSpy.mockImplementation(async (_url: string, body: unknown, onEvent: (event: string, data: unknown) => void) => {
      const message = String((body as { message?: string }).message ?? '')
      onEvent('done', {
        reply: `回答：${message}`,
        history: [
          { role: 'user', text: message },
          { role: 'assistant', text: `回答：${message}` },
        ],
        sessionId: 'SESSION-AUTOFILL',
        encounterId: 'E2',
      })
    })
    const { bindings, unmount } = captureAssistant()
    await nextTick()
    await bindings.loadPatients()
    expect(bindings.selectedEncounterId.value).toBe('')

    await bindings.send('患者10005的过敏史')
    expect(bindings.selectedEncounterId.value).toBe('E2')
    expect(bindings.loading.value).toBe(false)

    await bindings.send('第二轮提问')
    expect(apiStreamSpy).toHaveBeenCalledTimes(2)
    expect(bindings.loading.value).toBe(false)
    unmount()
  })

  it('uses :deep selectors for v-html Markdown child nodes in scoped styles', () => {
    const src = readFileSync(resolve(__dirname, '../components/UnifiedAiAssistant.vue'), 'utf8')
    const css = [...src.matchAll(/<style[^>]*>([\s\S]*?)<\/style>/g)].map((m) => m[1] ?? '').join('\n')
    expect(css).toContain('.ai-md :deep(')
    expect(css).toContain('.ai-md :deep(.md-heading)')
    expect(css).toContain('.ai-md :deep(.md-p)')
    expect(css).toContain('.ai-md :deep(.md-list)')
    expect(css).toContain('.ai-md :deep(code)')
    expect(css).toContain('.ai-md :deep(strong)')
    expect(css).not.toMatch(/#[0-9a-fA-F]{3,6}\b/)
  })

  it('supports copyReply, sessionError feedback and regenerateLast without duplicating user turns', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    vi.stubGlobal('navigator', { clipboard: { writeText } })
    const { bindings, unmount } = captureAssistant()
    await nextTick()

    bindings.copyReply('**回答正文**', 0)
    expect(writeText).toHaveBeenCalledWith('**回答正文**')
    expect(bindings.copiedIndex.value).toBe(0)

    apiGetSpy.mockRejectedValueOnce(new Error('sessions unavailable'))
    await bindings.loadSessions()
    expect(bindings.sessionError.value).toContain('历史会话加载失败')
    bindings.newSession()
    expect(bindings.sessionError.value).toBe('')

    bindings.turns.value = [
      { role: 'user', text: '第一问' },
      { role: 'assistant', text: '第一答' },
      { role: 'user', text: '第二问' },
      { role: 'assistant', text: '第二答' },
    ]
    bindings.regenerateLast()
    await vi.waitFor(() => {
      expect(bindings.loading.value).toBe(false)
      expect(bindings.turns.value).toHaveLength(2)
    })
    expect(bindings.turns.value[0]).toMatchObject({ role: 'user', text: '第二问' })
    expect(bindings.turns.value[1]).toMatchObject({ role: 'assistant', text: '回答：第二问' })
    const lastCall = apiStreamSpy.mock.calls[apiStreamSpy.mock.calls.length - 1]
    expect((lastCall?.[1] as { message?: string })?.message).toBe('第二问')
    unmount()
  })
})
