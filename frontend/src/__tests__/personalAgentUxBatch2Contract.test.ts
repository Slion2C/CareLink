import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createRenderer, defineComponent, h, nextTick, ssrContextKey, type App } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import * as clientApi from '../api/client'
import * as emrApi from '../api/emr'
import { useAuthStore } from '../stores/auth'
import UnifiedAiAssistant from '../components/UnifiedAiAssistant.vue'
import { renderSafeMarkdown } from '../utils/safeMarkdown'

const routerMock = vi.hoisted(() => ({ push: vi.fn() }))

vi.mock('vue-router', () => ({
  useRouter: () => routerMock,
}))

const srcRoot = resolve(__dirname, '..')

function styleBlocksOf(vueSource: string): string {
  const matches = [...vueSource.matchAll(/<style[^>]*>([\s\S]*?)<\/style>/g)]
  return matches.map((m) => m[1] ?? '').join('\n')
}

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

describe('Personal Agent Batch 2: layering, Quiet Clinic visual tokens, safe Markdown & abortable streaming', () => {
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
    vi.spyOn(emrApi, 'fetchEmrPatients').mockResolvedValue([])
    vi.spyOn(clientApi, 'apiGet').mockResolvedValue([])
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  it('enforces composable layering: UnifiedAiAssistant and ProfileView have zero direct @/api/ imports', () => {
    const assistantSrc = readFileSync(resolve(srcRoot, 'components/UnifiedAiAssistant.vue'), 'utf8')
    const profileSrc = readFileSync(resolve(srcRoot, 'views/ProfileView.vue'), 'utf8')

    expect(assistantSrc).not.toMatch(/from\s+['"]@\/api\//)
    expect(assistantSrc).not.toMatch(/from\s+['"]\.\.\/api\//)
    expect(profileSrc).not.toMatch(/from\s+['"]@\/api\//)
    expect(profileSrc).not.toMatch(/from\s+['"]\.\.\/api\//)
    // ProfileView maps role codes to Chinese labels rather than joining raw English role codes
    expect(profileSrc).not.toContain("auth.roles.join(' / ')")
    expect(profileSrc).toContain('formatDurationSeconds')
  })

  it('aligns UnifiedAiAssistant styles with Quiet Clinic design tokens (zero hardcoded hex, focus-visible, reduced-motion, tabular-nums)', () => {
    const assistantSrc = readFileSync(resolve(srcRoot, 'components/UnifiedAiAssistant.vue'), 'utf8')
    const css = styleBlocksOf(assistantSrc)

    expect(css).not.toMatch(/#[0-9a-fA-F]{3,6}\b/)
    expect(css).toContain('var(--accent)')
    expect(css).toContain(':focus-visible')
    expect(css).toContain('tabular-nums')
    expect(css).toContain('prefers-reduced-motion')
  })

  it('renders safe Markdown lists/bold/code while strictly escaping raw HTML and XSS vectors', () => {
    const html = renderSafeMarkdown(
      '### 过敏提示\n- **青霉素** 禁用\n- 建议核对 `头孢克洛`\n\n1. 先查过敏史\n2. 再开医嘱\n\n<script>alert(1)</script><img src=x onerror=alert(2)>',
    )
    expect(html).toContain('<strong>青霉素</strong>')
    expect(html).toContain('<code>头孢克洛</code>')
    expect(html).toContain('<ul')
    expect(html).toContain('<ol')
    expect(html).not.toContain('<script>')
    expect(html).not.toContain('<img')
    expect(html).toContain('&lt;script&gt;alert(1)&lt;/script&gt;')
  })

  it('propagates external AbortSignal in apiStream and aborts cleanly', async () => {
    const controller = new AbortController()
    const fetchMock = vi.fn((_url: string, init?: RequestInit) => new Promise((_resolve, reject) => {
      init?.signal?.addEventListener('abort', () => {
        const err = new Error('Aborted')
        err.name = 'AbortError'
        reject(err)
      })
    }))
    vi.stubGlobal('fetch', fetchMock)

    const promise = clientApi.apiStream('/ai/assistant/chat/stream', { message: 'hi' }, () => {}, {
      signal: controller.signal,
    })
    controller.abort()
    await expect(promise).rejects.toMatchObject({ name: 'AbortError' })
  })

  it('supports stopGeneration during streaming: aborts in-flight stream, keeps partial text and does not show error text', async () => {
    let capturedSignal: AbortSignal | undefined
    vi.spyOn(clientApi, 'apiStream').mockImplementation(async (_url, _body, onEvent, options) => {
      capturedSignal = options?.signal
      onEvent('token', { type: 'token', delta: '已完成前半段回答' })
      await new Promise<void>((_resolve, reject) => {
        options?.signal?.addEventListener('abort', () => {
          const err = new Error('Aborted')
          err.name = 'AbortError'
          reject(err)
        })
      })
    })

    const { bindings, unmount } = captureAssistant()
    await nextTick()

    const sendPromise = bindings.send('长回答测试')
    await nextTick()
    expect(bindings.loading.value).toBe(true)
    expect(capturedSignal?.aborted).toBe(false)

    bindings.stopGeneration()
    await sendPromise

    expect(capturedSignal?.aborted).toBe(true)
    expect(bindings.loading.value).toBe(false)
    const lastAssistant = [...bindings.turns.value].reverse().find((t: any) => t.role === 'assistant')
    expect(lastAssistant?.text).toContain('已完成前半段回答')
    expect(lastAssistant?.text).not.toContain('助手暂时不可用')
    expect(lastAssistant?.stopped).toBe(true)

    unmount()
  })
})
