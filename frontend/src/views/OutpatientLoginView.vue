<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { OUTPATIENT_DOCTOR_ROLES, type RoleCode, type WorkstationMode } from '@/types/api'
import { homePathFor, useAuthStore } from '@/stores/auth'
import { useDemoAuth } from '@/composables/useDemoAuth'
import { JwtRejected, parseAccessToken } from '@/utils/jwt'
import { outpatientManualTokenError } from '@/utils/workstation'

const ROLE_LABEL: Record<RoleCode, string> = {
  RESIDENT: '住院医师 · 门诊坐诊',
  ATTENDING: '主治医师 · 门诊坐诊',
  CHIEF: '主任医师 · 门诊坐诊',
  NURSE: '护士',
  HEAD_NURSE: '护士长',
  QC_OFFICER: '质控员',
  ADMIN: '管理员',
}

const ROLE_HINT: Record<RoleCode, string> = {
  RESIDENT: '门诊接诊、过敏史、检查检验、处方与门诊病历',
  ATTENDING: '门诊接诊、过敏史、检查检验、处方与门诊病历',
  CHIEF: '门诊接诊、过敏史、检查检验、处方与门诊病历',
  NURSE: '',
  HEAD_NURSE: '',
  QC_OFFICER: '',
  ADMIN: '',
}

const auth = useAuthStore()
const demo = useDemoAuth()
const router = useRouter()
const route = useRoute()
const manualToken = ref('')
const manualOpen = ref<string[]>([])

async function loginAs(role: RoleCode) {
  try {
    const issued = await demo.loginAs(role, 'OUTPATIENT')
    auth.setSession({
      userId: issued.userId,
      username: issued.username,
      roles: issued.roles,
      token: issued.token,
      wardIds: issued.wardIds,
      departmentId: issued.departmentId,
      workspace: 'OUTPATIENT',
    })
    await goNext(issued.roles, 'OUTPATIENT')
  } catch (error) {
    ElMessage.error(demo.errorMessage.value || '门诊演示登录失败')
  }
}

function loginWithToken() {
  try {
    const parsed = parseAccessToken(manualToken.value)
    const rejection = outpatientManualTokenError(parsed)
    if (rejection) {
      ElMessage.error(rejection)
      return
    }
    auth.setSession({
      userId: parsed.userId,
      username: parsed.username,
      roles: parsed.roles,
      token: parsed.token,
      wardIds: parsed.wardIds,
      departmentId: parsed.departmentId,
      workspace: 'OUTPATIENT',
    })
    void goNext(parsed.roles, 'OUTPATIENT')
  } catch (error) {
    ElMessage.error(error instanceof JwtRejected ? error.message : '令牌无法解析，请粘贴完整 JWT')
  }
}

async function goNext(roles: readonly RoleCode[], workspace: WorkstationMode) {
  const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : ''
  if (redirect.startsWith('/') && !redirect.startsWith('/login')) {
    await router.replace(redirect)
    return
  }
  await router.replace(homePathFor(roles, workspace))
}

function goInpatientLogin() {
  void router.push('/login')
}
</script>

<template>
  <main class="outpatient-login">
    <section class="outpatient-login__panel">
      <div class="outpatient-login__switch">
        <el-button plain @click="goInpatientLogin">前往住院工作站登录</el-button>
      </div>
      <div class="outpatient-login__brand">
        <h1>门诊医生站 · 门诊接诊与病历助手</h1>
        <p>以门诊医生身份登录，仅包含候诊叫号、过敏史、检查检验、处方与门诊病历功能，不包含住院功能。</p>
      </div>
      <div class="outpatient-login__grid">
        <button
          v-for="role in OUTPATIENT_DOCTOR_ROLES"
          :key="role"
          type="button"
          class="outpatient-login__card"
          :disabled="demo.loading.value"
          @click="loginAs(role)"
        >
          <strong>{{ ROLE_LABEL[role] }}</strong>
          <span>{{ ROLE_HINT[role] }}</span>
        </button>
      </div>
      <el-collapse v-model="manualOpen" class="outpatient-login__manual">
        <el-collapse-item title="手动输入联调 JWT" name="manual">
          <el-input
            v-model="manualToken"
            type="textarea"
            :rows="4"
            placeholder="粘贴门诊医生专用 JWT（Bearer 后面的部分），不会写入地址栏"
          />
          <el-button style="margin-top: 12px" type="primary" @click="loginWithToken">使用该令牌登录</el-button>
        </el-collapse-item>
      </el-collapse>
    </section>
  </main>
</template>

<style scoped>
.outpatient-login {
  min-height: 100vh;
  display: grid;
  place-items: center;
  padding: 32px 16px;
  background: linear-gradient(160deg, #ecfeff 0%, #e0f2fe 45%, #f0f9ff 100%);
}

.outpatient-login__panel {
  width: min(920px, 100%);
  padding: 28px;
  border-radius: 18px;
  border: 1px solid #a5f3fc;
  background: rgba(255, 255, 255, 0.92);
  box-shadow: 0 20px 60px rgba(8, 145, 178, 0.16);
}

.outpatient-login__switch {
  display: flex;
  justify-content: flex-end;
  margin-bottom: 12px;
}

.outpatient-login__brand h1 {
  margin: 0 0 8px;
  color: #0e7490;
}

.outpatient-login__brand p {
  margin: 0 0 18px;
  color: #155e75;
}

.outpatient-login__grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}

.outpatient-login__card {
  text-align: left;
  padding: 16px;
  border: 1px solid #67e8f9;
  border-radius: 12px;
  background: #f0fdff;
  cursor: pointer;
}

.outpatient-login__card:hover {
  border-color: #06b6d4;
  background: #cffafe;
}

.outpatient-login__card strong,
.outpatient-login__card span {
  display: block;
}

.outpatient-login__card strong {
  color: #0e7490;
}

.outpatient-login__card span {
  margin-top: 6px;
  color: #155e75;
  font-size: 13px;
}
</style>
