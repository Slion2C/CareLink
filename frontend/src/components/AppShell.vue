<script setup lang="ts">
import { computed, defineAsyncComponent, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { INPATIENT_LOGIN_ROLES, OUTPATIENT_LOGIN_ROLES, type RoleCode, type WorkstationMode } from '@/types/api'
import { homePathFor, useAuthStore } from '@/stores/auth'
import { useDemoAuth } from '@/composables/useDemoAuth'
import { logoutSession } from '@/api/auth'
import { useRolePermissions } from '@/composables/useRolePermissions'
import { useUiPrefsStore } from '@/stores/uiPrefs'
import UnifiedAiAssistant from '@/components/UnifiedAiAssistant.vue'
import './AppShell.styles.scss'

const DemoMockSandboxDrawer = defineAsyncComponent(() => import('@/components/DemoMockSandboxDrawer.vue'))

defineProps<{ title: string }>()

const ROLE_LABEL: Record<RoleCode, string> = {
  RESIDENT: '住院医师',
  ATTENDING: '主治医师',
  CHIEF: '主任医师',
  DOCTOR: '医生',
  EXAM_DOCTOR: '检查医生',
  PHARMACIST: '药师',
  NURSE: '护士',
  HEAD_NURSE: '护士长',
  QC_OFFICER: '质控员',
  ADMIN: '管理员',
}

const auth = useAuthStore()
const { showClinicalNav, canManageConsultations, navAdmissions, navBeds, navOrders, navNursing, navEmr, navQc, navDischarge, navHandover } = useRolePermissions()
const route = useRoute()
const router = useRouter()
const demo = useDemoAuth()
const showDemoSwitch = import.meta.env.DEV
const sandboxOpen = ref(false)

// 兼容既有持久化键名：'carelink-sidebar-collapsed' 统一由 uiPrefs Pinia Store 管理
const uiPrefs = useUiPrefsStore()
uiPrefs.refreshFromStorage()
const sidebarCollapsed = computed(() => uiPrefs.sidebarCollapsed)
const sidebarToggleLabel = computed(() => (sidebarCollapsed.value ? '展开侧边栏' : '收起侧边栏'))
const shellClass = computed(() => ({
  'shell--admin': auth.canManageConfig,
  'shell--outpatient': auth.isOutpatientWorkspace,
  'shell--sidebar-collapsed': sidebarCollapsed.value,
}))

function toggleSidebar() {
  uiPrefs.toggleSidebar()
}

const roleText = computed(() => auth.roles.map((role) => ROLE_LABEL[role]).join('、') || '未登录')
const doctorAvatar = computed(() => (auth.username || '医').slice(0, 1))
const demoRoles = computed<readonly RoleCode[]>(() =>
  auth.isOutpatientWorkspace ? OUTPATIENT_LOGIN_ROLES : INPATIENT_LOGIN_ROLES)

async function switchRole(role: RoleCode) {
  try {
    const target: WorkstationMode | undefined = auth.isOutpatientWorkspace
      ? 'OUTPATIENT'
      : auth.isInpatientWorkspace
        ? 'INPATIENT'
        : undefined
    const issued = await demo.loginAs(role, target)
    const workspace = issued.workstation ?? target ?? null
    auth.setSession({
      userId: issued.userId,
      username: issued.username,
      roles: issued.roles,
      token: issued.token,
      wardIds: issued.wardIds,
      departmentId: issued.departmentId,
      workspace,
    })
    await router.push(homePathFor(issued.roles, workspace))
  } catch {
    // 错误文案留在侧栏。
  }
}

async function logout() {
  const target = auth.isOutpatientWorkspace ? '/login/outpatient' : '/login'
  try {
    await logoutSession()
  } catch {
    // 远端注销失败仍清本地会话。
  }
  auth.clearSession()
  void router.replace(target)
}

function switchWorkstation(path: string) {
  auth.clearSession()
  void router.replace(path)
}
</script>

<template>
  <div
    class="shell"
    :class="shellClass"
  >
    <aside class="shell__side">
      <div class="shell__brand">
        <span class="shell__logo" aria-hidden="true">+</span>
        <span class="shell__brand-text">
          {{ auth.isOutpatientWorkspace ? '门诊医生站' : '住院病历助手' }}
        </span>
      </div>

      <div class="shell__nav">
        <template v-if="auth.isOutpatientWorkspace">
          <div class="shell__nav-label">门诊工作</div>
          <el-menu :default-active="route.path" router class="shell__menu">
            <el-menu-item index="/outpatient" title="门诊医生站">
              <span class="shell__menu-icon" aria-hidden="true">门</span>
              <span class="shell__menu-text">门诊医生站</span>
            </el-menu-item>
            <el-menu-item index="/consultations" title="门诊问病">
              <span class="shell__menu-icon" aria-hidden="true">问</span>
              <span class="shell__menu-text">门诊问病</span>
            </el-menu-item>
            <el-menu-item index="/emr" title="门诊电子病历">
              <span class="shell__menu-icon" aria-hidden="true">历</span>
              <span class="shell__menu-text">门诊电子病历</span>
            </el-menu-item>
          </el-menu>
        </template>
        <template v-else>
          <div class="shell__nav-label">{{ auth.isInpatientWorkspace ? '住院工作' : '临床工作' }}</div>
          <el-menu :default-active="route.path" router class="shell__menu">
            <el-menu-item index="/" title="住院工作台">
              <span class="shell__menu-icon" aria-hidden="true">工</span>
              <span class="shell__menu-text">住院工作台</span>
            </el-menu-item>
            <el-menu-item v-if="navAdmissions" index="/admissions" title="入院申请与接收">
              <span class="shell__menu-icon" aria-hidden="true">入</span>
              <span class="shell__menu-text">入院申请与接收</span>
            </el-menu-item>
            <el-menu-item v-if="navBeds" index="/beds" title="病区床位看板">
              <span class="shell__menu-icon" aria-hidden="true">床</span>
              <span class="shell__menu-text">病区床位看板</span>
            </el-menu-item>
            <el-menu-item v-if="navOrders" index="/orders" title="住院医嘱">
              <span class="shell__menu-icon" aria-hidden="true">嘱</span>
              <span class="shell__menu-text">住院医嘱</span>
            </el-menu-item>
            <el-menu-item v-if="navNursing" index="/nursing" title="护理任务与工作量">
              <span class="shell__menu-icon" aria-hidden="true">护</span>
              <span class="shell__menu-text">护理任务与工作量</span>
            </el-menu-item>
            <el-menu-item v-if="canManageConsultations" index="/consultations" title="医生问病">
              <span class="shell__menu-icon" aria-hidden="true">问</span>
              <span class="shell__menu-text">医生问病</span>
            </el-menu-item>
            <el-menu-item v-if="navEmr" index="/emr" title="电子病历">
              <span class="shell__menu-icon" aria-hidden="true">历</span>
              <span class="shell__menu-text">电子病历</span>
            </el-menu-item>
            <el-menu-item v-if="showClinicalNav && !auth.isInpatientWorkspace" index="/outpatient" title="门诊医生站">
              <span class="shell__menu-icon" aria-hidden="true">门</span>
              <span class="shell__menu-text">门诊医生站</span>
            </el-menu-item>
            <el-menu-item v-if="navQc" index="/qc" title="质控看板">
              <span class="shell__menu-icon" aria-hidden="true">质</span>
              <span class="shell__menu-text">质控看板</span>
            </el-menu-item>
            <el-menu-item v-if="navDischarge" index="/discharge" title="出院准备与结算">
              <span class="shell__menu-icon" aria-hidden="true">出</span>
              <span class="shell__menu-text">出院准备与结算</span>
            </el-menu-item>
            <el-menu-item v-if="navHandover" index="/handover" title="危急值与交接班">
              <span class="shell__menu-icon" aria-hidden="true">危</span>
              <span class="shell__menu-text">危急值与交接班</span>
            </el-menu-item>
            <el-menu-item v-if="auth.canManageConfig" index="/config" title="基础配置管理">
              <span class="shell__menu-icon" aria-hidden="true">配</span>
              <span class="shell__menu-text">基础配置管理</span>
            </el-menu-item>
          </el-menu>
        </template>
      </div>

      <div v-if="showDemoSwitch" class="shell__demo">
        <p>切换岗位</p>
        <div class="shell__demo-grid">
          <el-button
            v-for="role in demoRoles"
            :key="role"
            size="small"
            :loading="demo.loading.value"
            @click="switchRole(role)"
          >
            {{ ROLE_LABEL[role] }}
          </el-button>
        </div>
        <p v-if="demo.errorMessage.value" class="shell__demo-error">{{ demo.errorMessage.value }}</p>
      </div>
    </aside>

    <section class="shell__main">
      <header class="shell__top">
        <div class="shell__top-left">
          <button
            type="button"
            class="shell__sidebar-toggle"
            :aria-label="sidebarToggleLabel"
            :title="sidebarToggleLabel"
            :aria-expanded="!sidebarCollapsed"
            @click="toggleSidebar"
          >
            <span class="shell__sidebar-toggle-icon" aria-hidden="true">{{ sidebarCollapsed ? '»' : '«' }}</span>
          </button>
          <h1>{{ title }}</h1>
          <span class="shell__crumb">{{ auth.isOutpatientWorkspace ? '门诊工作站' : '住院工作站' }}</span>
        </div>
        <div class="shell__user">
          <el-tag v-if="auth.isOutpatientWorkspace" type="info" size="small">门诊工作站</el-tag>
          <el-tag v-else-if="auth.isInpatientWorkspace" type="info" size="small">住院工作站</el-tag>
          <div class="shell__doctor">
            <span class="shell__avatar" aria-hidden="true">{{ doctorAvatar }}</span>
            <div class="shell__doctor-meta">
              <strong>{{ auth.username || '未登录' }}</strong>
              <span>{{ roleText }}</span>
            </div>
          </div>
          <el-button
            v-if="showDemoSwitch"
            link
            type="primary"
            @click="sandboxOpen = true"
          >
            联调工具
          </el-button>
          <el-button
            v-if="auth.isOutpatientWorkspace"
            link
            type="primary"
            @click="switchWorkstation('/login')"
          >
            切换至住院工作站
          </el-button>
          <el-button
            v-else-if="auth.isInpatientWorkspace"
            link
            type="primary"
            @click="switchWorkstation('/login/outpatient')"
          >
            切换至门诊医生站
          </el-button>
          <el-button link type="primary" @click="router.push('/profile')">个人信息</el-button>
          <el-button link type="danger" @click="logout">退出</el-button>
        </div>
      </header>
      <div class="shell__body">
        <slot />
      </div>
    </section>
    <DemoMockSandboxDrawer v-if="showDemoSwitch" v-model="sandboxOpen" />
  </div>
    <UnifiedAiAssistant />
</template>

<style scoped>
.shell { display: grid; grid-template-columns: var(--sidebar-w, 240px) minmax(0, 1fr); transition: grid-template-columns 0.22s ease; min-height: 100vh; min-height: 100dvh; background: var(--bg); }
.shell--sidebar-collapsed { grid-template-columns: var(--sidebar-collapsed, 64px) minmax(0, 1fr); }
.shell--sidebar-collapsed .shell__brand { justify-content: center; }
.shell--sidebar-collapsed .shell__brand-text, .shell--sidebar-collapsed .shell__nav-label, .shell--sidebar-collapsed .shell__demo, .shell--sidebar-collapsed .shell__menu-text { display: none; }
.shell--sidebar-collapsed .shell__menu-icon { display: inline-flex; }
.shell--sidebar-collapsed .shell__menu :deep(.el-menu-item.is-active) .shell__menu-icon { background: var(--accent); color: var(--surface); }
.shell__sidebar-toggle:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
@media (max-width: 1024px) { .shell__menu-icon { display: inline-flex; } .shell__menu-text { display: none; } }
@media (max-width: 720px) { .shell { grid-template-columns: minmax(0, 1fr); } .shell__side { display: none; } }
@media (prefers-reduced-motion: reduce) { .shell * { transition-duration: 0.01ms !important; } }
</style>
