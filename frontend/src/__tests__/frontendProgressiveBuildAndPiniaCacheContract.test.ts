import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import * as configApi from '../api/config'
import * as emrApi from '../api/emr'
import { routes } from '../router'
import { useAuthStore } from '../stores/auth'
import { useClinicalCacheStore } from '../stores/clinicalCache'
import { useUiPrefsStore } from '../stores/uiPrefs'
import { useAiPrefillStore } from '../stores/aiPrefill'

const frontendRoot = resolve(__dirname, '../..')

function memoryStorage() {
  const data = new Map<string, string>()
  return {
    getItem: (key: string) => data.get(key) ?? null,
    setItem: (key: string, value: string) => { data.set(key, String(value)) },
    removeItem: (key: string) => { data.delete(key) },
    clear: () => { data.clear() },
  }
}

describe('Stage A: Progressive frontend build & Pinia long-lived client cache contract', () => {
  let localStore: ReturnType<typeof memoryStorage>
  let sessionStore: ReturnType<typeof memoryStorage>

  beforeEach(() => {
    vi.restoreAllMocks()
    localStore = memoryStorage()
    sessionStore = memoryStorage()
    vi.stubGlobal('localStorage', localStore)
    vi.stubGlobal('sessionStorage', sessionStore)
    setActivePinia(createPinia())
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  it('uses lazy dynamic imports for all routes and configures vendor manualChunks in vite.config.ts', () => {
    expect(routes.length).toBeGreaterThanOrEqual(15)
    for (const route of routes) {
      expect(typeof route.component, `route ${route.path} must use lazy () => import(...)`).toBe('function')
    }

    const routerSrc = readFileSync(resolve(frontendRoot, 'src/router/index.ts'), 'utf8')
    expect(routerSrc).not.toMatch(/^import\s+\w+View\s+from\s+['"]@\/views\//m)

    const viteSrc = readFileSync(resolve(frontendRoot, 'vite.config.ts'), 'utf8')
    expect(viteSrc).toContain('manualChunks')
    expect(viteSrc).toContain('vendor-element-plus')
    expect(viteSrc).toContain('vendor-echarts')
    expect(viteSrc).toContain('vendor-vue')
    expect(viteSrc).toContain('cssCodeSplit')
  })

  it('uses defineAsyncComponent for heavy visualization/dev subcomponents', () => {
    const bedBoardSrc = readFileSync(resolve(frontendRoot, 'src/views/BedBoardView.vue'), 'utf8')
    const workbenchSrc = readFileSync(resolve(frontendRoot, 'src/views/WorkbenchHomeView.vue'), 'utf8')
    const shellSrc = readFileSync(resolve(frontendRoot, 'src/components/AppShell.vue'), 'utf8')

    expect(bedBoardSrc).toContain('defineAsyncComponent')
    expect(workbenchSrc).toContain('defineAsyncComponent')
    expect(shellSrc).toContain('defineAsyncComponent')
  })

  it('caches long-lived clinical reference data in Pinia with TTL, in-flight dedup, persistence and invalidation', async () => {
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-cache-1',
      wardIds: ['W01'],
      departmentId: '1001',
      workspace: 'INPATIENT',
    })

    const wardsData = [
      {
        wardId: 'W01',
        wardCode: 'W01',
        wardName: '呼吸一病区',
        departmentId: '1001',
        genderPolicy: 'MIXED',
        isolationSupported: true,
        status: 'ACTIVE',
      },
    ]
    const wardsSpy = vi.spyOn(configApi, 'fetchWards').mockImplementation(
      () => new Promise((resolveDone) => setTimeout(() => resolveDone(wardsData), 15)),
    )
    const templatesSpy = vi.spyOn(emrApi, 'fetchEmrTemplates').mockResolvedValue([
      {
        templateId: 'T1',
        code: 'TPL_DAILY',
        recordType: 'DAILY_COURSE',
        name: '日常病程记录',
        templateVersion: '1.0',
        sectionSchema: {},
        status: 'ACTIVE',
      },
    ])

    const cache = useClinicalCacheStore()

    // 1. 并发请求去重：同时调用两次仅发 1 次 HTTP
    const [first, second] = await Promise.all([cache.getWards(), cache.getWards()])
    expect(wardsSpy).toHaveBeenCalledTimes(1)
    expect(first).toHaveLength(1)
    expect(second[0].wardName).toBe('呼吸一病区')

    // 2. TTL 内再次读取命中缓存，不发请求
    const cached = await cache.getWards()
    expect(wardsSpy).toHaveBeenCalledTimes(1)
    expect(cached[0].wardCode).toBe('W01')

    // 3. 模拟页面刷新（新建 Pinia 实例）：应能从 localStorage 持久化缓存恢复，不重复请求
    setActivePinia(createPinia())
    const restoredAuth = useAuthStore()
    restoredAuth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-cache-1',
      wardIds: ['W01'],
      departmentId: '1001',
      workspace: 'INPATIENT',
    })
    const restoredCache = useClinicalCacheStore()
    const afterReload = await restoredCache.getWards()
    expect(wardsSpy).toHaveBeenCalledTimes(1)
    expect(afterReload[0].wardName).toBe('呼吸一病区')

    // 4. 写后主动失效：invalidate 后重新拉取
    restoredCache.invalidate('wards')
    await restoredCache.getWards()
    expect(wardsSpy).toHaveBeenCalledTimes(2)

    // 5. 病历模板缓存 + force 刷新
    await restoredCache.getEmrTemplates()
    await restoredCache.getEmrTemplates()
    expect(templatesSpy).toHaveBeenCalledTimes(1)
    await restoredCache.getEmrTemplates({ force: true })
    expect(templatesSpy).toHaveBeenCalledTimes(2)

    // 6. 退出登录清空内存与持久化缓存
    restoredAuth.clearSession()
    expect(restoredCache.wards).toEqual([])
    expect(restoredCache.emrTemplates).toEqual([])
  })

  it('centralizes sidebar preference in uiPrefs Pinia store and AI prefill payload in aiPrefill Pinia store', () => {
    const uiPrefs = useUiPrefsStore()
    expect(uiPrefs.sidebarCollapsed).toBe(false)
    uiPrefs.toggleSidebar()
    expect(uiPrefs.sidebarCollapsed).toBe(true)
    expect(localStore.getItem('carelink-sidebar-collapsed')).toBe('1')

    const prefill = useAiPrefillStore()
    prefill.setPending({
      type: 'prefill',
      navigateTo: '/orders',
      label: '跳转并填入医嘱',
      payload: { form: 'batch-orders', batchText: '阿莫西林 0.5g tid' },
    })
    expect(sessionStore.getItem('ai-pending-prefill')).toContain('batch-orders')
    const consumed = prefill.consumePending()
    expect(consumed?.payload.form).toBe('batch-orders')
    expect(prefill.pending).toBeNull()
    expect(sessionStore.getItem('ai-pending-prefill')).toBeNull()
  })
})
