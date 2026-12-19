import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '@/stores/auth'
import type { UserRole } from '@/types'
import '@/types/router'

const DOCTOR_ROLES: UserRole[] = ['RESIDENT', 'ATTENDING', 'CHIEF']
const CLINICAL_ROLES: UserRole[] = ['RESIDENT', 'ATTENDING', 'CHIEF', 'HEAD_NURSE', 'NURSE']

export const ROLE_HOME_MAP: Record<UserRole, string> = {
  RESIDENT: '/inpatient/workbench',
  ATTENDING: '/inpatient/workbench',
  CHIEF: '/inpatient/workbench',
  HEAD_NURSE: '/inpatient/beds',
  NURSE: '/inpatient/nursing/tasks',
  QC_OFFICER: '/inpatient/qc',
  ADMIN: '/inpatient/admin/config',
}

const routes: RouteRecordRaw[] = [
  { path: '/', redirect: '/inpatient/workbench' },
  {
    path: '/login',
    name: 'login',
    component: () => import('@/views/LoginView.vue'),
    meta: { layout: 'blank', title: '登录' },
  },
  {
    path: '/inpatient/workbench',
    name: 'workbench',
    component: () => import('@/views/InpatientWorkbenchView.vue'),
    meta: { layout: 'shell', shellTheme: 'doctor', navId: 'workbench', title: '住院医生工作台', roles: DOCTOR_ROLES },
  },
  {
    path: '/inpatient/admissions',
    name: 'admissions',
    component: () => import('@/views/AdmissionListView.vue'),
    meta: { layout: 'shell', shellTheme: 'doctor', navId: 'admissions', title: '住院申请与在院列表', roles: [...DOCTOR_ROLES, 'HEAD_NURSE'] },
  },
  {
    path: '/inpatient/beds',
    name: 'beds',
    component: () => import('@/views/BedBoardView.vue'),
    meta: { layout: 'shell', shellTheme: 'doctor', navId: 'beds', title: '病区床位看板', roles: [...CLINICAL_ROLES, 'QC_OFFICER'] },
  },
  {
    path: '/inpatient/patients/:admissionNo/orders',
    name: 'orders',
    component: () => import('@/views/OrderPathwayView.vue'),
    meta: { layout: 'shell', shellTheme: 'doctor', navId: 'orders', title: '医嘱与 AI 意图', roles: CLINICAL_ROLES },
  },
  {
    path: '/inpatient/patients/:admissionNo/emr',
    name: 'emr',
    component: () => import('@/views/EmrEditorView.vue'),
    meta: { layout: 'shell', shellTheme: 'doctor', navId: 'emr', title: '结构化病历编辑器', roles: [...DOCTOR_ROLES, 'QC_OFFICER'] },
  },
  {
    path: '/inpatient/patients/:admissionNo/archives',
    name: 'archives',
    component: () => import('@/views/EmrArchiveView.vue'),
    meta: { layout: 'shell', shellTheme: 'doctor', navId: 'archives', title: '病历版本与归档日志', roles: [...DOCTOR_ROLES, 'QC_OFFICER', 'ADMIN'] },
  },
  {
    path: '/inpatient/nursing/tasks',
    name: 'nursing-tasks',
    component: () => import('@/views/NursingQueueView.vue'),
    meta: { layout: 'shell', shellTheme: 'doctor', navId: 'nursing-tasks', title: '护理任务队列', roles: CLINICAL_ROLES },
  },
  {
    path: '/inpatient/patients/:admissionNo/discharge',
    name: 'discharge',
    component: () => import('@/views/DischargeSettlementView.vue'),
    meta: { layout: 'shell', shellTheme: 'doctor', navId: 'discharge', title: '出院小结与结算', roles: CLINICAL_ROLES },
  },
  {
    path: '/inpatient/handover',
    name: 'handover',
    component: () => import('@/views/HandoverView.vue'),
    meta: { layout: 'shell', shellTheme: 'doctor', navId: 'handover', title: 'SBAR 交接班汇总', roles: CLINICAL_ROLES },
  },
  {
    path: '/inpatient/share-summary',
    name: 'share-summary',
    component: () => import('@/views/EmrShareSummaryView.vue'),
    meta: { layout: 'shell', shellTheme: 'doctor', navId: 'share-summary', title: '门诊/转科/转院摘要引用', roles: [...DOCTOR_ROLES, 'QC_OFFICER', 'ADMIN'] },
  },
  {
    path: '/inpatient/qc',
    name: 'qc',
    component: () => import('@/views/QualityControlView.vue'),
    meta: { layout: 'shell', shellTheme: 'admin', navId: 'qc', title: '院感与质控抽检看板', roles: [...DOCTOR_ROLES, 'HEAD_NURSE', 'QC_OFFICER'] },
  },
  {
    path: '/inpatient/admin/config',
    name: 'admin-config',
    component: () => import('@/views/AdminConfigView.vue'),
    meta: { layout: 'shell', shellTheme: 'admin', navId: 'admin-config', title: '模板与路径配置', roles: ['ADMIN'] },
  },
]

export const router = createRouter({
  history: createWebHistory(),
  routes,
})

router.beforeEach((to) => {
  if (to.name === 'login') return true
  const auth = useAuthStore()
  if (!auth.isAuthenticated) {
    return { path: '/login', query: { redirect: to.fullPath } }
  }
  const allowedRoles = to.meta.roles
  if (allowedRoles && allowedRoles.length > 0 && !allowedRoles.includes(auth.user.role)) {
    ElMessage.warning(`当前角色「${auth.user.roleLabel}」无权访问「${to.meta.title || to.path}」，已返回首页`)
    const fallback = ROLE_HOME_MAP[auth.user.role] || '/inpatient/workbench'
    return to.path === fallback ? true : fallback
  }
  return true
})

router.afterEach((to) => {
  document.title = to.meta.title ? `${to.meta.title} · 住院病历助手` : '住院病历助手'
})

export default router
