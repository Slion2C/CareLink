import { beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { applyAuthGuards, routes } from '../router'
import { useAuthStore } from '../stores/auth'
import { rolePermissions } from '../composables/useRolePermissions'
import type { RoleCode } from '../types/api'

describe('Nursing role isolation behavior', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  it('exposes navNursing and nursing action permissions only to the correct roles', () => {
    const doctorRoles: RoleCode[] = ['RESIDENT', 'ATTENDING', 'CHIEF']
    for (const role of doctorRoles) {
      const flags = rolePermissions([role])
      expect(flags.navNursing, `${role} navNursing`).toBe(false)
      expect(flags.canAssignNursingTasks, `${role} canAssign`).toBe(false)
      expect(flags.canExecuteNursingTasks, `${role} canExecute`).toBe(false)
      // 医生线原有住院业务导航不变
      expect(flags.navOrders).toBe(true)
      expect(flags.navBeds).toBe(true)
      expect(flags.navAdmissions).toBe(true)
      expect(flags.canManageOrders).toBe(true)
    }

    for (const role of ['DOCTOR', 'EXAM_DOCTOR', 'PHARMACIST', 'ADMIN'] as const) {
      const flags = rolePermissions([role])
      expect(flags.navNursing, `${role} navNursing`).toBe(false)
      expect(flags.canAssignNursingTasks, `${role} canAssign`).toBe(false)
      expect(flags.canExecuteNursingTasks, `${role} canExecute`).toBe(false)
    }
    expect(rolePermissions(['PATIENT' as unknown as RoleCode]).navNursing).toBe(false)
    expect(rolePermissions([]).navNursing).toBe(false)

    const nurse = rolePermissions(['NURSE'])
    expect(nurse.navNursing).toBe(true)
    expect(nurse.canAssignNursingTasks).toBe(false)
    expect(nurse.canExecuteNursingTasks).toBe(true)
    expect(nurse.navBeds).toBe(true)
    expect(nurse.navOrders).toBe(true)
    expect(nurse.navHandover).toBe(true)

    const headNurse = rolePermissions(['HEAD_NURSE'])
    expect(headNurse.navNursing).toBe(true)
    expect(headNurse.canAssignNursingTasks).toBe(true)
    expect(headNurse.canExecuteNursingTasks).toBe(true)
    expect(headNurse.navAdmissions).toBe(true)
    expect(headNurse.navDischarge).toBe(true)

    const qc = rolePermissions(['QC_OFFICER'])
    expect(qc.navNursing).toBe(true)
    expect(qc.canAssignNursingTasks).toBe(false)
    expect(qc.canExecuteNursingTasks).toBe(false)
    expect(qc.navQc).toBe(true)
    expect(qc.navEmr).toBe(true)
    expect(qc.navOrders).toBe(false)
    expect(qc.navBeds).toBe(false)
  })

  it('redirects non-nursing roles away from /nursing while keeping doctors on /orders and allowing nurse line/QC', async () => {
    const router = createRouter({ history: createMemoryHistory(), routes })
    applyAuthGuards(router)
    const auth = useAuthStore()

    auth.setSession({ userId: '2001', username: 'resident', roles: ['RESIDENT'], token: 'tok-resident' })
    await router.push('/orders')
    expect(router.currentRoute.value.path).toBe('/orders')
    await router.push('/nursing')
    expect(router.currentRoute.value.path).toBe('/')

    for (const role of ['ATTENDING', 'CHIEF', 'DOCTOR', 'EXAM_DOCTOR', 'PHARMACIST'] as const) {
      auth.setSession({ userId: '2002', username: role.toLowerCase(), roles: [role], token: `tok-${role}` })
      await router.push('/orders')
      await router.push('/nursing')
      expect(router.currentRoute.value.path, `${role} blocked from /nursing`).toBe('/')
    }

    auth.setSession({ userId: '9001', username: 'admin', roles: ['ADMIN'], token: 'tok-admin' })
    await router.push('/nursing')
    expect(router.currentRoute.value.path).toBe('/config')
    expect(rolePermissions(['ADMIN']).navOrders).toBe(false)
    await router.push('/orders')
    expect(router.currentRoute.value.path).toBe('/config')

    for (const role of ['NURSE', 'HEAD_NURSE', 'QC_OFFICER'] as const) {
      auth.setSession({ userId: '2010', username: role.toLowerCase(), roles: [role], token: `tok-${role}` })
      await router.push('/nursing')
      expect(router.currentRoute.value.path, `${role} allowed to /nursing`).toBe('/nursing')
      await router.push('/')
    }
  })

  it('keeps outpatient workstation denial priority over nursing route guard and marks /nursing meta', async () => {
    const nursing = routes.find((route) => route.path === '/nursing')
    expect(nursing?.meta?.requiresNursing).toBe(true)

    const router = createRouter({ history: createMemoryHistory(), routes })
    applyAuthGuards(router)
    const auth = useAuthStore()
    auth.setSession({
      userId: '2010',
      username: 'outpatient-nurse',
      roles: ['NURSE'],
      token: 'tok-outpatient-nurse',
      workspace: 'OUTPATIENT',
    })
    await router.push('/nursing')
    expect(router.currentRoute.value.path).toBe('/outpatient')
  })
})
