import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { createRenderer, defineComponent, h, ssrContextKey, type App } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import { useAuthStore } from '../stores/auth'
import AppShell from '../components/AppShell.vue'

const routerMock = vi.hoisted(() => ({ push: vi.fn(), replace: vi.fn() }))
const routeState = vi.hoisted(() => ({ path: '/', query: {} as Record<string, string> }))

vi.mock('vue-router', () => ({
  useRoute: () => routeState,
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

interface HostNode { children: HostNode[]; parent?: HostNode | null }
function hostNode(): HostNode { return { children: [], parent: null } }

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

function captureAppShell() {
  let captured: Record<string, any> | null = null
  const wrapper = defineComponent({
    setup() {
      const target = AppShell as unknown as {
        setup: (props: unknown, ctx: unknown) => Record<string, any>
      }
      captured = target.setup({ title: '测试页面' }, { expose: () => undefined })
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

function shellSource(): string {
  return readFileSync(resolve(__dirname, '../components/AppShell.vue'), 'utf8').replace(/\r\n/g, '\n')
}

describe('AppShell sidebar collapse behavior', () => {
  let localStore: ReturnType<typeof memoryStorage>
  let sessionStore: ReturnType<typeof memoryStorage>

  beforeEach(() => {
    vi.restoreAllMocks()
    routerMock.push.mockReset()
    routerMock.replace.mockReset()
    routeState.path = '/'
    routeState.query = {}
    localStore = memoryStorage()
    sessionStore = memoryStorage()
    vi.stubGlobal('localStorage', localStore)
    vi.stubGlobal('sessionStorage', sessionStore)
    setActivePinia(createPinia())
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-shell',
      wardIds: ['W01'],
      departmentId: '1001',
      workspace: 'INPATIENT',
    })
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  it('defaults to expanded, toggles collapsed/expanded, updates class/label and persists to localStorage', () => {
    const { bindings, unmount } = captureAppShell()
    expect(bindings.sidebarCollapsed.value).toBe(false)
    expect(bindings.shellClass.value['shell--sidebar-collapsed']).toBe(false)
    expect(bindings.sidebarToggleLabel.value).toBe('收起侧边栏')
    expect(localStore.getItem('carelink-sidebar-collapsed')).toBeNull()

    bindings.toggleSidebar()
    expect(bindings.sidebarCollapsed.value).toBe(true)
    expect(bindings.shellClass.value).toMatchObject({ 'shell--sidebar-collapsed': true })
    expect(bindings.sidebarToggleLabel.value).toBe('展开侧边栏')
    expect(localStore.getItem('carelink-sidebar-collapsed')).toBe('1')

    bindings.toggleSidebar()
    expect(bindings.sidebarCollapsed.value).toBe(false)
    expect(bindings.shellClass.value['shell--sidebar-collapsed']).toBe(false)
    expect(bindings.sidebarToggleLabel.value).toBe('收起侧边栏')
    expect(localStore.getItem('carelink-sidebar-collapsed')).toBe('0')
    unmount()
  })

  it('reads persisted collapsed state on init and restores expanded state after toggle', () => {
    localStore.setItem('carelink-sidebar-collapsed', '1')
    const { bindings, unmount } = captureAppShell()
    expect(bindings.sidebarCollapsed.value).toBe(true)
    expect(bindings.shellClass.value).toMatchObject({ 'shell--sidebar-collapsed': true })
    expect(bindings.sidebarToggleLabel.value).toBe('展开侧边栏')

    bindings.toggleSidebar()
    expect(bindings.sidebarCollapsed.value).toBe(false)
    expect(localStore.getItem('carelink-sidebar-collapsed')).toBe('0')
    unmount()

    localStore.setItem('carelink-sidebar-collapsed', '0')
    const second = captureAppShell()
    expect(second.bindings.sidebarCollapsed.value).toBe(false)
    second.unmount()
  })

  it('tolerates unavailable/throwing localStorage (test/SSR privacy mode)', () => {
    vi.stubGlobal('localStorage', {
      getItem: () => { throw new Error('blocked') },
      setItem: () => { throw new Error('blocked') },
    })
    const { bindings, unmount } = captureAppShell()
    expect(bindings.sidebarCollapsed.value).toBe(false)
    expect(() => bindings.toggleSidebar()).not.toThrow()
    expect(bindings.sidebarCollapsed.value).toBe(true)
    expect(bindings.sidebarToggleLabel.value).toBe('展开侧边栏')
    unmount()

    vi.stubGlobal('localStorage', undefined)
    const noStorage = captureAppShell()
    expect(noStorage.bindings.sidebarCollapsed.value).toBe(false)
    expect(() => noStorage.bindings.toggleSidebar()).not.toThrow()
    noStorage.unmount()
  })

  it('wires toggle button/class binding and keeps icon+title for every inpatient and outpatient menu item', () => {
    const shell = shellSource()

    // 根元素 class 绑定与折叠按钮可访问性/状态提示
    expect(shell).toContain(':class="shellClass"')
    expect(shell).toContain('class="shell__sidebar-toggle"')
    expect(shell).toContain(':aria-label="sidebarToggleLabel"')
    expect(shell).toContain(':title="sidebarToggleLabel"')
    expect(shell).toContain(':aria-expanded="!sidebarCollapsed"')
    expect(shell).toContain('@click="toggleSidebar"')
    expect(shell).toContain("'carelink-sidebar-collapsed'")

    // 展开 240px / 收起 64px 网格列宽与平滑过渡
    expect(shell).toContain('grid-template-columns: var(--sidebar-w, 240px) minmax(0, 1fr);')
    expect(shell).toContain('grid-template-columns: var(--sidebar-collapsed, 64px) minmax(0, 1fr);')
    expect(shell).toContain('transition: grid-template-columns 0.22s ease;')

    // 收起时隐藏品牌文字/分组标题/演示角色区/菜单文字，仅显示居中 logo 与首字图标
    expect(shell).toMatch(/\.shell--sidebar-collapsed\s+\.shell__brand\s*\{[^}]*justify-content:\s*center/)
    for (const hidden of ['.shell__brand-text', '.shell__nav-label', '.shell__demo', '.shell__menu-text']) {
      expect(shell).toMatch(new RegExp(`\\.shell--sidebar-collapsed[^{]*${hidden.replace('.', '\\.')}[^{]*\\{[^}]*display:\\s*none`))
    }
    expect(shell).toMatch(/\.shell--sidebar-collapsed\s+\.shell__menu-icon\s*\{[^}]*display:\s*inline-flex/)
    expect(shell).toContain('.shell--sidebar-collapsed .shell__menu :deep(.el-menu-item.is-active) .shell__menu-icon')

    // 住院 + 门诊全部菜单项均有 title（悬浮完整菜单名）和首字徽标
    const items: Array<[string, string]> = [
      ['住院工作台', '工'],
      ['入院申请与接收', '入'],
      ['病区床位看板', '床'],
      ['住院医嘱', '嘱'],
      ['护理任务与工作量', '护'],
      ['医生问病', '问'],
      ['电子病历', '历'],
      ['门诊医生站', '门'],
      ['门诊问病', '问'],
      ['门诊电子病历', '历'],
      ['质控看板', '质'],
      ['出院准备与结算', '出'],
      ['危急值与交接班', '危'],
      ['基础配置管理', '配'],
    ]
    for (const [title, icon] of items) {
      expect(shell).toMatch(new RegExp(
        `title="${title}"[^>]*>\\s*<span class="shell__menu-icon" aria-hidden="true">${icon}</span>\\s*<span class="shell__menu-text">${title}</span>`,
      ))
    }
    // 保留 el-menu router 路由跳转、权限 v-if 与窄屏行为
    expect(shell).toContain('<el-menu :default-active="route.path" router class="shell__menu">')
    expect(shell).toContain('v-if="navAdmissions"')
    expect(shell).toContain('v-if="auth.canManageConfig"')
    expect(shell).toContain('@media (max-width: 1024px)')
    expect(shell).toContain('@media (max-width: 720px)')
    expect(shell).toMatch(/@media \(max-width: 1024px\)[\s\S]*?\.shell__menu-icon\s*\{[^}]*display:\s*inline-flex/)
    expect(shell).toMatch(/@media \(max-width: 1024px\)[\s\S]*?\.shell__menu-text\s*\{[^}]*display:\s*none/)
    expect(shell).toMatch(/@media \(max-width: 720px\)[\s\S]*?\.shell__side\s*\{[^}]*display:\s*none/)
  })
})
