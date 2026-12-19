<template>
  <div class="login-page">
    <div class="login-card card">
      <div class="brand">
        <div class="sidebar-logo">+</div>
        <div>
          <h1>AI 智慧云脑诊疗平台</h1>
          <p>住院病历助手 · 前端原型（T4-3）</p>
        </div>
      </div>

      <p class="hint">请选择一个演示角色直接进入对应工作区（纯前端 Mock 模式，无需后端服务）。</p>

      <div class="role-grid">
        <button
          v-for="u in users"
          :key="u.id"
          type="button"
          class="role-item"
          @click="enter(u.role)"
        >
          <div class="user-avatar">{{ u.name.slice(0, 1) }}</div>
          <div class="role-meta">
            <strong>{{ u.name }} · {{ u.roleLabel }}</strong>
            <span>{{ u.title }} · {{ u.department }}</span>
          </div>
          <el-icon><ArrowRight /></el-icon>
        </button>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { useRouter } from 'vue-router'
import { DEMO_USERS } from '@/mock/inpatientData'
import { useAuthStore } from '@/stores/auth'
import type { UserRole } from '@/types'

const router = useRouter()
const auth = useAuthStore()
const users = DEMO_USERS

function enter(role: UserRole) {
  auth.loginAsRole(role)
  const homeMap: Record<UserRole, string> = {
    RESIDENT: '/inpatient/workbench',
    ATTENDING: '/inpatient/workbench',
    CHIEF: '/inpatient/workbench',
    HEAD_NURSE: '/inpatient/beds',
    NURSE: '/inpatient/nursing/tasks',
    QC_OFFICER: '/inpatient/qc',
    ADMIN: '/inpatient/admin/config',
  }
  router.push(homeMap[role])
}
</script>

<style scoped>
.login-page {
  min-height: 100vh;
  display: grid;
  place-items: center;
  padding: 24px;
  background: var(--bg);
}
.login-card { width: 100%; max-width: 480px; }
.brand { display: flex; align-items: center; gap: 12px; margin-bottom: 16px; }
.brand h1 { font-size: 18px; font-weight: 700; }
.brand p { font-size: 12px; color: var(--muted); }
.hint { font-size: 13px; color: var(--muted); margin-bottom: 16px; }
.role-grid { display: grid; gap: 10px; }
.role-item {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 12px 14px;
  border: 1px solid var(--border);
  border-radius: 12px;
  background: var(--surface);
  text-align: left;
  transition: border-color 0.15s, background 0.15s;
}
.role-item:hover {
  border-color: var(--accent);
  background: var(--accent-light);
}
.role-meta { flex: 1; display: flex; flex-direction: column; gap: 2px; }
.role-meta strong { font-size: 14px; color: var(--fg); }
.role-meta span { font-size: 12px; color: var(--muted); }
</style>
