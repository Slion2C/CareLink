<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { INPATIENT_LOGIN_ROLES, type RoleCode, type WorkstationMode } from '@/types/api'
import { homePathFor, useAuthStore } from '@/stores/auth'
import { useDemoAuth } from '@/composables/useDemoAuth'
import { JwtRejected, parseAccessToken } from '@/utils/jwt'
import { inpatientManualTokenError } from '@/utils/workstation'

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

const ROLE_HINT: Record<RoleCode, string> = {
  RESIDENT: '书写病程，不能签字',
  ATTENDING: '可审核并签字',
  CHIEF: '终审，并可批超上限加床',
  DOCTOR: '基础医生角色，门诊准入见门诊医生站',
  EXAM_DOCTOR: '检查医生，纯检查角色不可进门诊医生站',
  PHARMACIST: '药师，纯药师角色不可进门诊医生站',
  NURSE: '校对医嘱与护理任务',
  HEAD_NURSE: '病区护士长',
  QC_OFFICER: '质控阅览，无签字权',
  ADMIN: '基础配置，无临床签字权',
}

const auth = useAuthStore()
const demo = useDemoAuth()
const router = useRouter()
const route = useRoute()
const manualToken = ref('')
const manualOpen = ref<string[]>([])

async function loginAs(role: RoleCode) {
  try {
    const issued = await demo.loginAs(role, 'INPATIENT')
    auth.setSession({
      userId: issued.userId,
      username: issued.username,
      roles: issued.roles,
      token: issued.token,
      wardIds: issued.wardIds,
      departmentId: issued.departmentId,
      workspace: 'INPATIENT',
    })
    await goNext(issued.roles, 'INPATIENT')
  } catch (error) {
    ElMessage.error(demo.errorMessage.value || '演示登录失败')
  }
}

function loginWithToken() {
  try {
    const parsed = parseAccessToken(manualToken.value)
    const rejection = inpatientManualTokenError(parsed)
    if (rejection) {
      ElMessage.error(rejection)
      return
    }
    const workspace: WorkstationMode = parsed.workstation ?? 'INPATIENT'
    auth.setSession({
      userId: parsed.userId,
      username: parsed.username,
      roles: parsed.roles,
      token: parsed.token,
      wardIds: parsed.wardIds,
      departmentId: parsed.departmentId,
      workspace,
    })
    void goNext(parsed.roles, workspace)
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

function goOutpatientLogin() {
  void router.push('/login/outpatient')
}

</script>

<template>
  <main class="login">
    <section class="login__panel">
      <div class="login__switch">
        <el-button type="primary" plain @click="goOutpatientLogin">前往门诊医生站登录</el-button>
      </div>
      <h1>住院工作站 · 住院病历助手</h1>
      <p>以住院工作站身份登录，包含入院、床位、医嘱、护理、住院问病与住院电子病历功能。选择演示角色获取本地 JWT。</p>
      <div class="login__grid">
        <button
          v-for="role in INPATIENT_LOGIN_ROLES"
          :key="role"
          type="button"
          class="login__card"
          :disabled="demo.loading.value"
          @click="loginAs(role)"
        >
          <strong>{{ ROLE_LABEL[role] }}</strong>
          <span>{{ ROLE_HINT[role] }}</span>
        </button>
      </div>
      <el-collapse v-model="manualOpen">
        <el-collapse-item title="手动输入联调 JWT" name="manual">
          <el-input
            v-model="manualToken"
            type="textarea"
            :rows="4"
            placeholder="粘贴 Bearer 后面的 JWT，不会写入地址栏"
          />
          <el-button style="margin-top: 12px" type="primary" @click="loginWithToken">使用该令牌登录</el-button>
        </el-collapse-item>
      </el-collapse>
    </section>
  </main>
</template>

<style scoped>
.login {
  min-height: 100vh;
  display: grid;
  place-items: center;
  padding: 32px 16px;
}

.login__panel {
  width: min(920px, 100%);
}

.login__switch {
  display: flex;
  justify-content: flex-end;
  margin-bottom: 12px;
}

.login__panel h1 {
  margin: 0 0 8px;
}

.login__panel p {
  margin: 0 0 16px;
  color: var(--muted);
}

.login__grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(200px, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}

.login__card {
  text-align: left;
  padding: 14px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface);
  cursor: pointer;
}

.login__card strong,
.login__card span {
  display: block;
}

.login__card span {
  margin-top: 6px;
  color: var(--muted);
  font-size: 13px;
}
</style>
