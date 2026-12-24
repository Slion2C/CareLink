import {
  createMemoryHistory,
  createRouter,
  createWebHistory,
  type RouteRecordRaw,
  type Router,
} from 'vue-router'
import { ElMessage } from 'element-plus'
import { homePathFor, useAuthStore } from '@/stores/auth'
import type { WorkstationMode } from '@/types/api'
import WorkbenchHomeView from '@/views/WorkbenchHomeView.vue'
import LoginView from '@/views/LoginView.vue'
import OutpatientLoginView from '@/views/OutpatientLoginView.vue'
import ConfigManagementView from '@/views/ConfigManagementView.vue'
import AdmissionListView from '@/views/AdmissionListView.vue'
import BedBoardView from '@/views/BedBoardView.vue'
import OrderManagementView from '@/views/OrderManagementView.vue'
import NursingWorkbenchView from '@/views/NursingWorkbenchView.vue'
import ConsultationView from '@/views/ConsultationView.vue'
import EmrWorkbenchView from '@/views/EmrWorkbenchView.vue'
import QualityControlView from '@/views/QualityControlView.vue'
import DischargeSettlementView from '@/views/DischargeSettlementView.vue'
import HandoverSafetyView from '@/views/HandoverSafetyView.vue'
import OutpatientStationView from '@/views/OutpatientStationView.vue'
import ProfileView from '@/views/ProfileView.vue'
import { rolePermissions } from '@/composables/useRolePermissions'

declare module 'vue-router' {
  interface RouteMeta {
    public?: boolean
    requiresAdmin?: boolean
    requiresDoctor?: boolean
    requiresClinical?: boolean
    requiresNursing?: boolean
    requiresOrders?: boolean
    workstation?: WorkstationMode | 'SHARED'
    title?: string
  }
}

export const routes: RouteRecordRaw[] = [
  {
    path: '/login',
    name: 'login',
    component: LoginView,
    meta: { public: true, title: '住院工作站登录' },
  },
  {
    path: '/login/outpatient',
    name: 'outpatient-login',
    component: OutpatientLoginView,
    meta: { public: true, title: '门诊医生站登录' },
  },
  {
    path: '/',
    name: 'workbench',
    component: WorkbenchHomeView,
    meta: { workstation: 'INPATIENT', title: '住院工作台' },
  },
  {
    path: '/admissions',
    name: 'admissions',
    component: AdmissionListView,
    meta: { workstation: 'INPATIENT', title: '入院申请与接收' },
  },
  {
    path: '/beds',
    name: 'beds',
    component: BedBoardView,
    meta: { workstation: 'INPATIENT', title: '病区床位看板' },
  },
  {
    path: '/orders',
    name: 'orders',
    component: OrderManagementView,
    meta: { requiresOrders: true, workstation: 'INPATIENT', title: '住院医嘱' },
  },
  {
    path: '/nursing',
    name: 'nursing',
    component: NursingWorkbenchView,
    meta: { requiresNursing: true, workstation: 'INPATIENT', title: '护理任务与工作量' },
  },
  {
    path: '/config',
    name: 'config',
    component: ConfigManagementView,
    meta: { requiresAdmin: true, workstation: 'INPATIENT', title: '基础配置' },
  },
  {
    path: '/consultations',
    name: 'consultations',
    component: ConsultationView,
    meta: { requiresDoctor: true, workstation: 'SHARED', title: '医生问病' },
  },
  {
    path: '/emr',
    name: 'emr',
    component: EmrWorkbenchView,
    meta: { requiresClinical: true, workstation: 'SHARED', title: '电子病历' },
  },
  {
    path: '/qc',
    name: 'qc',
    component: QualityControlView,
    meta: { requiresClinical: true, workstation: 'INPATIENT', title: '质控看板' },
  },
  {
    path: '/discharge',
    name: 'discharge',
    component: DischargeSettlementView,
    meta: { requiresClinical: true, workstation: 'INPATIENT', title: '出院准备与结算' },
  },
  {
    path: '/handover',
    name: 'handover',
    component: HandoverSafetyView,
    meta: { requiresClinical: true, workstation: 'INPATIENT', title: '危急值与交接班' },
  },
  {
    path: '/profile',
    name: 'profile',
    component: ProfileView,
    meta: { workstation: 'SHARED', title: '个人信息' },
  },
  {
    path: '/outpatient',
    name: 'outpatient',
    component: OutpatientStationView,
    meta: { requiresClinical: true, workstation: 'OUTPATIENT', title: '门诊医生站' },
  },
]

interface GuardMeta {
  public?: boolean
  requiresAdmin?: boolean
  requiresDoctor?: boolean
  requiresClinical?: boolean
  requiresNursing?: boolean
  requiresOrders?: boolean
  workstation?: WorkstationMode | 'SHARED'
}

function workspaceDeniedTarget(
  meta: GuardMeta,
  auth: ReturnType<typeof useAuthStore>,
): string | null {
  if (auth.isOutpatientWorkspace && meta.workstation === 'INPATIENT') {
    return '/outpatient'
  }
  if (auth.isInpatientWorkspace && meta.workstation === 'OUTPATIENT') {
    return homePathFor(auth.roles, auth.workspace)
  }
  return null
}

function clinicalRouteAllowed(
  meta: GuardMeta,
  flags: ReturnType<typeof rolePermissions>,
): boolean {
  if (!meta.requiresDoctor && !meta.requiresClinical) {
    return true
  }
  if (flags.showClinicalNav) {
    return true
  }
  // DOCTOR 的门诊准入不等于住院临床导航权限：仅放行门诊工作站路由；
  // 纯 EXAM_DOCTOR / PHARMACIST 无 canAccessOutpatientStation，仍被拒绝。
  return (meta.workstation === 'OUTPATIENT' || meta.workstation === 'SHARED')
    && flags.canAccessOutpatientStation
}

function deniedTargetFor(meta: GuardMeta, auth: ReturnType<typeof useAuthStore>): string | null {
  if (meta.public) {
    return null
  }
  if (!auth.isAuthenticated) {
    return meta.workstation === 'OUTPATIENT' ? '/login/outpatient' : '/login'
  }
  const workspaceDenied = workspaceDeniedTarget(meta, auth)
  if (workspaceDenied) {
    return workspaceDenied
  }
  if (meta.requiresAdmin && !auth.canManageConfig) {
    return '/'
  }
  const flags = rolePermissions(auth.roles, auth.workspace)
  if (!clinicalRouteAllowed(meta, flags)) {
    return auth.roles.includes('ADMIN') ? '/config' : '/'
  }
  if (meta.requiresNursing && !flags.navNursing) {
    return auth.roles.includes('ADMIN') ? '/config' : '/'
  }
  if (meta.requiresOrders && !flags.navOrders) {
    return auth.roles.includes('ADMIN') ? '/config' : '/'
  }
  if (meta.requiresDoctor && !flags.canManageConsultations) {
    return '/'
  }
  return null
}

export function applyAuthGuards(router: Router): void {
  router.beforeEach((to) => {
    const auth = useAuthStore()
    if (to.meta.public) {
      if (auth.isAuthenticated && (to.path === '/login' || to.path === '/login/outpatient')) {
        return homePathFor(auth.roles, auth.workspace)
      }
      return true
    }
    if (!auth.isAuthenticated) {
      const loginPath = to.meta.workstation === 'OUTPATIENT' ? '/login/outpatient' : '/login'
      return { path: loginPath, query: { redirect: to.fullPath } }
    }
    const workspaceDenied = workspaceDeniedTarget(to.meta, auth)
    if (workspaceDenied) {
      try {
        ElMessage.warning(
          auth.isOutpatientWorkspace
            ? '当前为门诊医生站会话，已拦截住院页面'
            : '当前为住院工作站会话，请先退出并切换至门诊医生站',
        )
      } catch {
        // 没有消息容器时仍然拦截路由。
      }
      return workspaceDenied
    }
    if (to.meta.requiresAdmin && !auth.canManageConfig) {
      try {
        ElMessage.warning('仅管理员可以进入基础配置')
      } catch {
        // 没有消息容器时仍然拦截路由。
      }
      return '/'
    }
    const flags = rolePermissions(auth.roles, auth.workspace)
    if (!clinicalRouteAllowed(to.meta, flags)) {
      return auth.roles.includes('ADMIN') ? '/config' : '/'
    }
    if (to.meta.requiresNursing && !flags.navNursing) {
      return auth.roles.includes('ADMIN') ? '/config' : '/'
    }
    if (to.meta.requiresOrders && !flags.navOrders) {
      return auth.roles.includes('ADMIN') ? '/config' : '/'
    }
    if (to.meta.requiresDoctor && !flags.canManageConsultations) {
      return '/'
    }
    return true
  })

  // Vue Router 对“目标地址与当前地址完全相同”的重复导航不会执行 beforeEach。
  // 会话角色在页面内切换后再次导航到当前地址时，这里先按最新角色判定并回落到可达页面。
  const rawPush = router.push.bind(router) as unknown as (...args: unknown[]) => Promise<unknown>
  const rawReplace = router.replace.bind(router) as unknown as (...args: unknown[]) => Promise<unknown>
  const guardedNavigate = (
    navigate: (...args: unknown[]) => Promise<unknown>,
    to: unknown,
    rest: unknown[],
  ): Promise<unknown> => {
    const auth = useAuthStore()
    const resolved = router.resolve(to as Parameters<Router['resolve']>[0])
    const current = router.currentRoute.value
    if (current.matched.length > 0 && resolved.fullPath === current.fullPath) {
      const denied = deniedTargetFor(resolved.meta, auth)
      if (denied) {
        return navigate(denied, ...rest)
      }
    }
    return navigate(to, ...rest)
  }
  router.push = ((to: unknown, ...rest: unknown[]) => guardedNavigate(rawPush, to, rest)) as Router['push']
  router.replace = ((to: unknown, ...rest: unknown[]) => guardedNavigate(rawReplace, to, rest)) as Router['replace']
}

const router = createRouter({
  history: typeof window === 'undefined' ? createMemoryHistory() : createWebHistory(),
  routes,
})

applyAuthGuards(router)

router.afterEach((to) => {
  if (typeof document === 'undefined') {
    return
  }
  const title = typeof to.meta.title === 'string' ? to.meta.title : '住院病历助手'
  document.title = `${title} · 住院病历助手`
})

export default router
