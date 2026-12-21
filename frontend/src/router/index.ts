import {
  createMemoryHistory,
  createRouter,
  createWebHistory,
  type RouteRecordRaw,
  type Router,
} from 'vue-router'
import { ElMessage } from 'element-plus'
import { homePathFor, useAuthStore } from '@/stores/auth'
import WorkbenchHomeView from '@/views/WorkbenchHomeView.vue'
import LoginView from '@/views/LoginView.vue'
import ConfigManagementView from '@/views/ConfigManagementView.vue'
import AdmissionListView from '@/views/AdmissionListView.vue'
import BedBoardView from '@/views/BedBoardView.vue'
import OrderManagementView from '@/views/OrderManagementView.vue'
import NursingWorkbenchView from '@/views/NursingWorkbenchView.vue'
import ConsultationView from '@/views/ConsultationView.vue'
import EmrWorkbenchView from '@/views/EmrWorkbenchView.vue'
import QualityControlView from '@/views/QualityControlView.vue'
import { rolePermissions } from '@/composables/useRolePermissions'

declare module 'vue-router' {
  interface RouteMeta {
    public?: boolean
    requiresAdmin?: boolean
    requiresDoctor?: boolean
    requiresClinical?: boolean
    title?: string
  }
}

export const routes: RouteRecordRaw[] = [
  {
    path: '/login',
    name: 'login',
    component: LoginView,
    meta: { public: true, title: '登录' },
  },
  {
    path: '/',
    name: 'workbench',
    component: WorkbenchHomeView,
    meta: { title: '住院工作台' },
  },
  {
    path: '/admissions',
    name: 'admissions',
    component: AdmissionListView,
    meta: { title: '入院申请与接收' },
  },
  {
    path: '/beds',
    name: 'beds',
    component: BedBoardView,
    meta: { title: '病区床位看板' },
  },
  {
    path: '/orders',
    name: 'orders',
    component: OrderManagementView,
    meta: { title: '住院医嘱' },
  },
  {
    path: '/nursing',
    name: 'nursing',
    component: NursingWorkbenchView,
    meta: { title: '护理任务与工作量' },
  },
  {
    path: '/config',
    name: 'config',
    component: ConfigManagementView,
    meta: { requiresAdmin: true, title: '基础配置' },
  },
  {
    path: '/consultations',
    name: 'consultations',
    component: ConsultationView,
    meta: { requiresDoctor: true, title: '医生问病' },
  },
  {
    path: '/emr',
    name: 'emr',
    component: EmrWorkbenchView,
    meta: { requiresClinical: true, title: '电子病历' },
  },
  {
    path: '/qc',
    name: 'qc',
    component: QualityControlView,
    meta: { requiresClinical: true, title: '质控看板' },
  },
]

export function applyAuthGuards(router: Router): void {
  router.beforeEach((to) => {
    const auth = useAuthStore()
    if (to.meta.public) {
      if (to.path === '/login' && auth.isAuthenticated) {
        return homePathFor(auth.roles)
      }
      return true
    }
    if (!auth.isAuthenticated) {
      return { path: '/login', query: { redirect: to.fullPath } }
    }
    if (to.meta.requiresAdmin && !auth.canManageConfig) {
      try {
        ElMessage.warning('仅管理员可以进入基础配置')
      } catch {
        // 没有消息容器时仍然拦截路由。
      }
      return '/'
    }
    const flags = rolePermissions(auth.roles)
    if ((to.meta.requiresDoctor || to.meta.requiresClinical) && !flags.showClinicalNav) {
      return auth.roles.includes('ADMIN') ? '/config' : '/'
    }
    if (to.meta.requiresDoctor && !flags.canManageConsultations) {
      return '/'
    }
    return true
  })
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
