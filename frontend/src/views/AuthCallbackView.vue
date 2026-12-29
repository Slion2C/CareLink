<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { homePathFor, loginPathFor, useAuthStore } from '@/stores/auth'
import { parseCallbackParams, useAuthCallback } from '@/composables/useAuthCallback'
import type { WorkstationMode } from '@/types/api'

const router = useRouter()
const auth = useAuthStore()
const { receive } = useAuthCallback()
const statusText = ref('正在确认登录身份，请稍候…')

onMounted(async () => {
  const { search, hash } = window.location
  // fragment token 第一时间从地址栏清除，不留浏览器历史；code 同样不保留。
  window.history.replaceState(null, '', '/auth/callback')

  let workstation: WorkstationMode = 'INPATIENT'
  try {
    workstation = parseCallbackParams(search, hash).workstation
  } catch {
    // 解析失败在 receive 中统一抛中文提示，此处仅决定回跳哪个登录页。
    workstation = hash.includes('outpatient') || search.includes('outpatient')
      ? 'OUTPATIENT'
      : 'INPATIENT'
  }

  try {
    const { session, workstation: targetWorkstation } = await receive(search, hash)
    auth.setSession({
      userId: session.userId,
      username: session.username,
      roles: session.roles,
      token: session.token,
      wardIds: session.wardIds,
      departmentId: session.departmentId,
      workspace: targetWorkstation,
    })
    await router.replace(homePathFor(session.roles, targetWorkstation))
  } catch (error) {
    const message = error instanceof Error ? error.message : '登录跳转已失效，请重新登录'
    statusText.value = message
    ElMessage.error(message)
    await router.replace(loginPathFor(workstation))
  }
})
</script>

<template>
  <main class="auth-callback-page">
    <div class="auth-callback-card" role="status">
      <span class="auth-callback-mark" aria-hidden="true">+</span>
      <h1>统一登录跳转</h1>
      <p>{{ statusText }}</p>
    </div>
  </main>
</template>

<style scoped>
.auth-callback-page {
  min-height: 100vh;
  min-height: 100dvh;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
}
.auth-callback-card {
  text-align: center;
  max-width: 360px;
}
.auth-callback-mark {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 44px;
  height: 44px;
  border-radius: 12px;
  font-size: 24px;
  font-weight: 700;
  color: var(--accent, #2563eb);
  border: 1px solid var(--border, #e5e7eb);
}
.auth-callback-card h1 {
  font-size: 20px;
  margin: 16px 0 8px;
}
.auth-callback-card p {
  margin: 0;
  color: var(--muted, #6b7280);
}
</style>
