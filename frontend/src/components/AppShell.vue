<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { INPATIENT_LOGIN_ROLES, OUTPATIENT_LOGIN_ROLES, type RoleCode, type WorkstationMode } from '@/types/api'
import { homePathFor, useAuthStore } from '@/stores/auth'
import { useDemoAuth } from '@/composables/useDemoAuth'
import { useRolePermissions } from '@/composables/useRolePermissions'
import DemoMockSandboxDrawer from '@/components/DemoMockSandboxDrawer.vue'
import UnifiedAiAssistant from '@/components/UnifiedAiAssistant.vue'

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

const SIDEBAR_COLLAPSED_STORAGE_KEY = 'carelink-sidebar-collapsed'
function readSidebarCollapsed(): boolean {
  try {
    if (typeof localStorage === 'undefined') {
      return false
    }
    return localStorage.getItem(SIDEBAR_COLLAPSED_STORAGE_KEY) === '1'
  } catch {
    return false
  }
}
const sidebarCollapsed = ref(readSidebarCollapsed())
const sidebarToggleLabel = computed(() => (sidebarCollapsed.value ? '展开侧边栏' : '收起侧边栏'))
const shellClass = computed(() => ({
  'shell--admin': auth.canManageConfig,
  'shell--outpatient': auth.isOutpatientWorkspace,
  'shell--sidebar-collapsed': sidebarCollapsed.value,
}))

function toggleSidebar() {
  sidebarCollapsed.value = !sidebarCollapsed.value
  try {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(SIDEBAR_COLLAPSED_STORAGE_KEY, sidebarCollapsed.value ? '1' : '0')
    }
  } catch {
    // 测试/隐私模式禁用存储时仅内存生效
  }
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

function logout() {
  const target = auth.isOutpatientWorkspace ? '/login/outpatient' : '/login'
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
        <p>演示角色</p>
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
            测试沙箱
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
.shell {
  display: grid;
  grid-template-columns: var(--sidebar-w, 240px) minmax(0, 1fr);
  transition: grid-template-columns 0.22s ease;
  min-height: 100vh;
  min-height: 100dvh;
  background: var(--bg);
}

.shell--sidebar-collapsed {
  grid-template-columns: var(--sidebar-collapsed, 64px) minmax(0, 1fr);
}

.shell__side {
  display: flex;
  flex-direction: column;
  background: linear-gradient(180deg, var(--surface) 0%, var(--surface-subtle, var(--surface)) 100%);
  border-right: 1px solid var(--border);
  box-shadow: var(--sidebar-shadow, none);
  min-width: 0;
  min-height: 100dvh;
}

.shell__brand {
  height: var(--header-h, 56px);
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 16px;
  border-bottom: 1px solid var(--border);
  background: var(--surface);
  flex-shrink: 0;
}

.shell__logo {
  width: 30px;
  height: 30px;
  border-radius: 8px;
  display: grid;
  place-items: center;
  background: var(--accent);
  color: #fff;
  font: 700 18px/1 var(--font-display);
  flex-shrink: 0;
}

.shell__brand-text {
  font: 600 15px/1.3 var(--font-display);
  color: var(--fg);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.shell__nav {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 12px 10px;
}

.shell__nav-label {
  padding: 12px 12px 8px;
  color: var(--muted);
  font: 500 11px/1 var(--font-body);
  letter-spacing: 0.08em;
}

.shell__menu {
  border-right: 0;
  background: transparent;
}

.shell__menu :deep(.el-menu-item) {
  position: relative;
  display: flex;
  align-items: center;
  gap: 9px;
  height: 42px;
  line-height: 42px;
  margin-bottom: 2px;
  padding: 0 12px !important;
  border-radius: 8px;
  color: var(--sidebar-fg, var(--fg));
  font: 500 14px/1 var(--font-body);
  transition:
    background-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    transform var(--duration-fast, 140ms) var(--ease-out, ease-out);
}

.shell__menu :deep(.el-menu-item):focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

.shell__menu :deep(.el-menu-item:active) {
  transform: translateY(0.5px);
}

.shell__menu-icon {
  display: none;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  flex-shrink: 0;
  border-radius: 8px;
  background: var(--fg-soft);
  color: var(--sidebar-fg, var(--fg));
  font: 600 13px/1 var(--font-body);
}

.shell__menu-text {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.shell__menu :deep(.el-menu-item:hover) {
  background: var(--fg-soft);
  color: var(--fg);
}

.shell__menu :deep(.el-menu-item.is-active) {
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
}

.shell__menu :deep(.el-menu-item.is-active::before) {
  content: '';
  position: absolute;
  left: 0;
  top: 8px;
  bottom: 8px;
  width: 3px;
  border-radius: 0 3px 3px 0;
  background: var(--accent);
}

.shell--sidebar-collapsed .shell__brand {
  justify-content: center;
  padding: 0;
}

.shell--sidebar-collapsed .shell__brand-text,
.shell--sidebar-collapsed .shell__nav-label,
.shell--sidebar-collapsed .shell__demo {
  display: none;
}

.shell--sidebar-collapsed .shell__nav {
  padding: 12px 8px;
}

.shell--sidebar-collapsed .shell__menu :deep(.el-menu-item) {
  justify-content: center;
  padding: 0 !important;
}

.shell--sidebar-collapsed .shell__menu-icon {
  display: inline-flex;
}

.shell--sidebar-collapsed .shell__menu-text {
  display: none;
}

.shell--sidebar-collapsed .shell__menu :deep(.el-menu-item.is-active) .shell__menu-icon {
  background: var(--accent);
  color: #fff;
}

.shell__demo {
  margin-top: auto;
  padding: 10px 12px 12px;
  border-top: 1px solid var(--border);
  background: color-mix(in oklch, var(--surface-subtle, var(--surface)) 76%, transparent);
}

.shell__demo p {
  margin: 0 0 8px;
  font-size: 11px;
  font-weight: 500;
  letter-spacing: 0.04em;
  color: var(--muted);
}

.shell__demo-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 6px;
}

.shell__demo-grid :deep(.el-button) {
  margin-left: 0;
  padding: 5px 6px;
  font-size: 11px;
}

.shell__demo-grid :deep(.el-button):focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

.shell__demo-error {
  color: var(--danger) !important;
}

.shell__main {
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 100vh;
  min-height: 100dvh;
}

.shell__top {
  position: sticky;
  top: 0;
  z-index: 50;
  height: var(--header-h, 56px);
  padding: 0 24px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  background: color-mix(in oklch, var(--surface) 94%, transparent);
  backdrop-filter: blur(12px);
  -webkit-backdrop-filter: blur(12px);
  border-bottom: 1px solid var(--border);
}

.shell__top-left {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.shell__sidebar-toggle {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 32px;
  height: 32px;
  flex-shrink: 0;
  padding: 0;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--surface);
  color: var(--fg);
  cursor: pointer;
  transition: background 0.15s ease, color 0.15s ease, border-color 0.15s ease;
}

.shell__sidebar-toggle:hover {
  background: var(--fg-soft);
  color: var(--accent);
  border-color: var(--accent);
}

.shell__sidebar-toggle:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

.shell__sidebar-toggle:active {
  transform: translateY(0.5px);
}

.shell__sidebar-toggle-icon {
  font-size: 18px;
  line-height: 1;
}

.shell__top h1 {
  margin: 0;
  font: 600 16px/1.3 var(--font-display);
  color: var(--fg);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.shell__crumb {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  color: var(--muted);
  font-size: 11px;
  white-space: nowrap;
}

.shell__crumb::before {
  content: '·';
  color: var(--muted);
  opacity: 0.55;
}

.shell__user {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  justify-content: flex-end;
}

.shell__user :deep(.el-button) {
  border-radius: 8px;
  transition: background-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    color var(--duration-fast, 140ms) var(--ease-out, ease-out);
}

.shell__user :deep(.el-button):focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

.shell__doctor {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 12px 4px 5px;
  border: 1px solid var(--border);
  border-radius: 999px;
  background: var(--fg-soft);
}

.shell__avatar {
  width: 30px;
  height: 30px;
  border-radius: 50%;
  display: grid;
  place-items: center;
  background: var(--accent);
  color: #fff;
  font: 600 13px/1 var(--font-display);
}

.shell__doctor-meta {
  display: flex;
  flex-direction: column;
  gap: 2px;
  line-height: 1.2;
}

.shell__doctor-meta strong {
  font-size: 13px;
  color: var(--fg);
}

.shell__doctor-meta span {
  font-size: 11px;
  color: var(--muted);
}

.shell__body {
  flex: 1;
  min-width: 0;
  padding: 18px 22px 26px;
}

.shell--outpatient .shell__side {
  background: var(--surface);
}

@media (max-width: 1024px) {
  .shell {
    grid-template-columns: 64px minmax(0, 1fr);
  }

  .shell__brand {
    justify-content: center;
    padding: 0;
  }

  .shell__brand-text,
  .shell__nav-label,
  .shell__demo {
    display: none;
  }

  .shell__nav {
    padding: 12px 8px;
  }

  .shell__menu :deep(.el-menu-item) {
    justify-content: center;
    padding: 0 !important;
    font-size: 12px;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .shell__menu-icon {
    display: inline-flex;
  }

  .shell__menu-text {
    display: none;
  }
}

@media (max-width: 720px) {
  .shell {
    grid-template-columns: 1fr;
  }

  .shell__side {
    display: none;
  }

  .shell__top {
    padding: 0 14px;
  }

  .shell__doctor-meta,
  .shell__crumb {
    display: none;
  }

  .shell__body {
    padding: 12px 12px 20px;
  }
}
</style>
