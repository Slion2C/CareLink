import { describe, it, expect, beforeEach } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { routes, applyAuthGuards } from '../router'
import { useAuthStore } from '../stores/auth'

/**
 * AGY T2C 前端路由守卫扩展契约红灯测试（严禁 Grok 删改断言）：
 * 验证 /admissions 与 /beds 受登录保护且临床角色可访问，同时 /config 继续严格仅 ADMIN 可进入。
 */
describe('Wave 2 Clinical Routes Guard Contract', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  it('redirects unauthenticated users to /login for /admissions and /beds', async () => {
    const router = createRouter({ history: createMemoryHistory(), routes })
    applyAuthGuards(router)

    await router.push('/admissions')
    await router.isReady()
    expect(router.currentRoute.value.path).toBe('/login')

    await router.push('/beds')
    expect(router.currentRoute.value.path).toBe('/login')
  })

  it('allows authenticated clinical roles into /admissions and /beds while still blocking /config', async () => {
    const router = createRouter({ history: createMemoryHistory(), routes })
    applyAuthGuards(router)
    const auth = useAuthStore()

    auth.setSession({ userId: '2010', username: 'head_nurse', roles: ['HEAD_NURSE'], token: 'tok-hn' })

    await router.push('/admissions')
    await router.isReady()
    expect(router.currentRoute.value.path).toBe('/admissions')

    await router.push('/beds')
    expect(router.currentRoute.value.path).toBe('/beds')

    await router.push('/config')
    expect(router.currentRoute.value.path).not.toBe('/config')
  })
})
