import { describe, it, expect, beforeEach } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { routes, applyAuthGuards } from '../router'
import { useAuthStore } from '../stores/auth'
import { rolePermissions } from '../composables/useRolePermissions'

/**
 * AGY T3B 前端医嘱/护理路由守卫与 7 角色权限门禁契约红灯测试（严禁 Grok 删改断言）。
 */
describe('Wave 3 Order and Nursing Routes & RBAC Contract', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  it('registers /orders and /nursing routes protected by authentication', async () => {
    const router = createRouter({ history: createMemoryHistory(), routes })
    applyAuthGuards(router)

    await router.push('/orders')
    await router.isReady()
    expect(router.currentRoute.value.path).toBe('/login')

    await router.push('/nursing')
    expect(router.currentRoute.value.path).toBe('/login')
  })

  it('allows clinical roles into /orders and /nursing while keeping /config admin-only', async () => {
    const router = createRouter({ history: createMemoryHistory(), routes })
    applyAuthGuards(router)
    const auth = useAuthStore()

    auth.setSession({ userId: '2011', username: 'nurse', roles: ['NURSE'], token: 'tok-nurse' })

    await router.push('/orders')
    await router.isReady()
    expect(router.currentRoute.value.path).toBe('/orders')
    expect(router.currentRoute.value.matched.length).toBeGreaterThan(0)

    await router.push('/nursing')
    expect(router.currentRoute.value.path).toBe('/nursing')
    expect(router.currentRoute.value.matched.length).toBeGreaterThan(0)

    await router.push('/config')
    expect(router.currentRoute.value.path).not.toBe('/config')
  })

  it('enforces 7-role permissions for order management, verification, nursing assignment and execution', () => {
    const doctor = rolePermissions(['RESIDENT'])
    expect(doctor.canManageOrders).toBe(true)
    expect(doctor.canVerifyOrders).toBe(false)
    expect(doctor.canAssignNursingTasks).toBe(false)
    expect(doctor.canExecuteNursingTasks).toBe(false)

    const nurse = rolePermissions(['NURSE'])
    expect(nurse.canManageOrders).toBe(false)
    expect(nurse.canVerifyOrders).toBe(true)
    expect(nurse.canAssignNursingTasks).toBe(false)
    expect(nurse.canExecuteNursingTasks).toBe(true)

    const headNurse = rolePermissions(['HEAD_NURSE'])
    expect(headNurse.canManageOrders).toBe(false)
    expect(headNurse.canVerifyOrders).toBe(true)
    expect(headNurse.canAssignNursingTasks).toBe(true)
    expect(headNurse.canExecuteNursingTasks).toBe(true)

    const qc = rolePermissions(['QC_OFFICER'])
    expect(qc.showClinicalNav).toBe(true)
    expect(qc.canManageOrders).toBe(false)
    expect(qc.canVerifyOrders).toBe(false)
    expect(qc.canAssignNursingTasks).toBe(false)
    expect(qc.canExecuteNursingTasks).toBe(false)

    const admin = rolePermissions(['ADMIN'])
    expect(admin.showClinicalNav).toBe(false)
    expect(admin.showConfig).toBe(true)
    expect(admin.canManageOrders).toBe(false)
    expect(admin.canVerifyOrders).toBe(false)
    expect(admin.canAssignNursingTasks).toBe(false)
    expect(admin.canExecuteNursingTasks).toBe(false)
  })
})
