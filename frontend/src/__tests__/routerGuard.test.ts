import { describe, it, expect, beforeEach } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { routes, applyAuthGuards } from '../router'
import { useAuthStore } from '../stores/auth'

/**
 * AGY T1B 前端路由守卫与 7 角色菜单访问契约红灯测试（严禁 Grok 删改断言）：
 * 验证未登录重定向 /login、非 ADMIN 拦截访问 /config、ADMIN 放行进入 /config。
 */
describe('Router Guard 7-Role Access Contract', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  it('redirects unauthenticated users to /login for protected routes', async () => {
    const router = createRouter({ history: createMemoryHistory(), routes })
    applyAuthGuards(router)

    await router.push('/config')
    await router.isReady()
    expect(router.currentRoute.value.path).toBe('/login')
  })

  it('blocks clinical non-ADMIN roles from /config and allows ADMIN', async () => {
    const router = createRouter({ history: createMemoryHistory(), routes })
    applyAuthGuards(router)
    const auth = useAuthStore()

    auth.setSession({ userId: 'U-RES', username: 'res1', roles: ['RESIDENT'], token: 'tok-res' })
    await router.push('/config')
    await router.isReady()
    expect(router.currentRoute.value.path).not.toBe('/config')

    auth.setSession({ userId: 'U-ADMIN', username: 'admin1', roles: ['ADMIN'], token: 'tok-admin' })
    await router.push('/config')
    expect(router.currentRoute.value.path).toBe('/config')
  })
})
