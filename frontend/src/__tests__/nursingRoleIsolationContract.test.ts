import { beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { routes, applyAuthGuards } from '../router'
import { useAuthStore } from '../stores/auth'
import { rolePermissions } from '../composables/useRolePermissions'

/**
 * AGY 护理任务与工作量角色隔离契约测试：
 * 护理模块仅允许 NURSE / HEAD_NURSE（执行/派工）与 QC_OFFICER（只读），
 * 医生线（RESIDENT/ATTENDING/CHIEF 等）不得看到菜单或访问 /nursing。
 * 严禁编码实现方删改断言。
 */
describe('Nursing Role Isolation Contract', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  it('hides nursing navigation from doctors/admin and keeps it for nurse line and QC', () => {
    for (const role of ['RESIDENT', 'ATTENDING', 'CHIEF', 'DOCTOR', 'EXAM_DOCTOR', 'PHARMACIST', 'ADMIN'] as const) {
      const flags = rolePermissions([role])
      expect(flags.navNursing, `${role} navNursing`).toBe(false)
    }

    const nurse = rolePermissions(['NURSE'])
    expect(nurse.navNursing).toBe(true)
    expect(nurse.canAssignNursingTasks).toBe(false)
    expect(nurse.canExecuteNursingTasks).toBe(true)

    const headNurse = rolePermissions(['HEAD_NURSE'])
    expect(headNurse.navNursing).toBe(true)
    expect(headNurse.canAssignNursingTasks).toBe(true)
    expect(headNurse.canExecuteNursingTasks).toBe(true)

    const qc = rolePermissions(['QC_OFFICER'])
    expect(qc.navNursing).toBe(true)
    expect(qc.canAssignNursingTasks).toBe(false)
    expect(qc.canExecuteNursingTasks).toBe(false)

    // 医生线原有医嘱权限不受影响
    const resident = rolePermissions(['RESIDENT'])
    expect(resident.canManageOrders).toBe(true)
    expect(resident.canAssignNursingTasks).toBe(false)
    expect(resident.canExecuteNursingTasks).toBe(false)
  })

  it('blocks doctor roles from /nursing route while allowing nurse line and QC', async () => {
    const router = createRouter({ history: createMemoryHistory(), routes })
    applyAuthGuards(router)
    const auth = useAuthStore()

    // 住院医师：不能进入 /nursing，但仍能进入 /orders
    auth.setSession({ userId: '2001', username: 'resident', roles: ['RESIDENT'], token: 'tok-resident' })
    await router.push('/nursing')
    await router.isReady()
    expect(router.currentRoute.value.path).not.toBe('/nursing')
    await router.push('/orders')
    expect(router.currentRoute.value.path).toBe('/orders')

    for (const role of ['ATTENDING', 'CHIEF'] as const) {
      auth.setSession({ userId: '2002', username: role.toLowerCase(), roles: [role], token: `tok-${role}` })
      await router.push('/nursing')
      expect(router.currentRoute.value.path, `${role} blocked from /nursing`).not.toBe('/nursing')
    }

    // 护理线与质控可进入 /nursing
    for (const role of ['NURSE', 'HEAD_NURSE', 'QC_OFFICER'] as const) {
      auth.setSession({ userId: '2010', username: role.toLowerCase(), roles: [role], token: `tok-${role}` })
      await router.push('/nursing')
      expect(router.currentRoute.value.path, `${role} allowed to /nursing`).toBe('/nursing')
    }

    // 管理员不清不能进入 /nursing
    auth.setSession({ userId: '9001', username: 'admin', roles: ['ADMIN'], token: 'tok-admin' })
    await router.push('/nursing')
    expect(router.currentRoute.value.path).not.toBe('/nursing')
  })

  it('registers /nursing with a dedicated nursing role guard flag', () => {
    const nursing = routes.find((route) => route.path === '/nursing')
    expect(nursing).toBeTruthy()
    expect((nursing?.meta as { requiresNursing?: boolean } | undefined)?.requiresNursing).toBe(true)
  })
})
