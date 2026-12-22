<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ROLE_CODES, type RoleCode } from '@/types/api'
import { homePathFor, useAuthStore } from '@/stores/auth'
import { useDemoAuth } from '@/composables/useDemoAuth'
import { useRolePermissions } from '@/composables/useRolePermissions'

defineProps<{ title: string }>()

const ROLE_LABEL: Record<RoleCode, string> = {
  RESIDENT: '住院医师',
  ATTENDING: '主治医师',
  CHIEF: '主任医师',
  NURSE: '护士',
  HEAD_NURSE: '护士长',
  QC_OFFICER: '质控员',
  ADMIN: '管理员',
}

const auth = useAuthStore()
const { showClinicalNav, canManageConsultations } = useRolePermissions()
const route = useRoute()
const router = useRouter()
const demo = useDemoAuth()
const showDemoSwitch = import.meta.env.DEV

const roleText = computed(() => auth.roles.map((role) => ROLE_LABEL[role]).join('、') || '未登录')

async function switchRole(role: RoleCode) {
  try {
    const issued = await demo.loginAs(role)
    auth.setSession({
      userId: issued.userId,
      username: issued.username,
      roles: issued.roles,
      token: issued.token,
      wardIds: issued.wardIds,
      departmentId: issued.departmentId,
    })
    await router.push(homePathFor(issued.roles))
  } catch {
    // 错误文案留在侧栏。
  }
}

function logout() {
  auth.clearSession()
  void router.replace('/login')
}
</script>

<template>
  <div class="shell" :class="{ 'shell--admin': auth.canManageConfig }">
    <aside class="shell__side">
      <div class="shell__brand">住院病历助手</div>
      <el-menu :default-active="route.path" router class="shell__menu">
        <el-menu-item index="/">住院工作台</el-menu-item>
        <el-menu-item v-if="showClinicalNav" index="/admissions">入院申请与接收</el-menu-item>
        <el-menu-item v-if="showClinicalNav" index="/beds">病区床位看板</el-menu-item>
        <el-menu-item v-if="showClinicalNav" index="/orders">住院医嘱</el-menu-item>
        <el-menu-item v-if="showClinicalNav" index="/nursing">护理任务与工作量</el-menu-item>
        <el-menu-item v-if="canManageConsultations" index="/consultations">医生问病</el-menu-item>
        <el-menu-item v-if="showClinicalNav" index="/emr">电子病历</el-menu-item>
        <el-menu-item v-if="showClinicalNav" index="/outpatient">门诊医生站</el-menu-item>
        <el-menu-item v-if="showClinicalNav" index="/qc">质控看板</el-menu-item>
        <el-menu-item v-if="showClinicalNav" index="/discharge">出院准备与结算</el-menu-item>
        <el-menu-item v-if="showClinicalNav" index="/handover">危急值与交接班</el-menu-item>
        <el-menu-item v-if="auth.canManageConfig" index="/config">基础配置管理</el-menu-item>
      </el-menu>
      <div v-if="showDemoSwitch" class="shell__demo">
        <p>演示角色</p>
        <el-button
          v-for="role in ROLE_CODES"
          :key="role"
          size="small"
          :loading="demo.loading.value"
          @click="switchRole(role)"
        >
          {{ ROLE_LABEL[role] }}
        </el-button>
        <p v-if="demo.errorMessage.value" class="shell__demo-error">{{ demo.errorMessage.value }}</p>
      </div>
    </aside>
    <section class="shell__main">
      <header class="shell__top">
        <h1>{{ title }}</h1>
        <div class="shell__user">
          <span>{{ auth.username || '未登录' }}</span>
          <el-tag size="small">{{ roleText }}</el-tag>
          <el-button link type="danger" @click="logout">退出</el-button>
        </div>
      </header>
      <div class="shell__body">
        <slot />
      </div>
    </section>
  </div>
</template>

<style scoped>
.shell {
  display: grid;
  grid-template-columns: 220px 1fr;
  min-height: 100vh;
  background: var(--bg);
}

.shell__side {
  display: flex;
  flex-direction: column;
  background: var(--surface);
  border-right: 1px solid var(--border);
}

.shell--admin .shell__side {
  background: oklch(24% 0.02 200);
  color: oklch(96% 0.01 200);
}

.shell--admin .shell__brand,
.shell--admin .shell__demo {
  color: inherit;
}

.shell__brand {
  padding: 18px 16px 8px;
  font-weight: 650;
}

.shell__menu {
  border-right: 0;
  background: transparent;
}

.shell__demo {
  margin-top: auto;
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  padding: 12px;
}

.shell__demo p {
  width: 100%;
  margin: 0 0 4px;
  font-size: 12px;
}

.shell__demo-error {
  color: var(--danger);
}

.shell__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  height: var(--header-h);
  padding: 0 20px;
  background: var(--surface);
  border-bottom: 1px solid var(--border);
}

.shell__top h1 {
  margin: 0;
  font-size: 18px;
}

.shell__user {
  display: flex;
  align-items: center;
  gap: 8px;
}

.shell__body {
  padding: 16px 20px 28px;
}
</style>
