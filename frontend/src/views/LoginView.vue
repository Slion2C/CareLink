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
    <aside class="login__brand">
      <div class="login__logo">+</div>
      <h2>住院病历助手</h2>
      <p>医患一体 AI 医疗平台 · 住院工作站</p>
      <ul>
        <li>三级医师审签与质控门控</li>
        <li>AI 病历起草，医生审阅签名</li>
        <li>危急值闭环与 SBAR 交接</li>
      </ul>
    </aside>
    <section class="login__panel">
      <div class="login__switch">
        <el-button type="primary" plain @click="goOutpatientLogin">前往门诊医生站登录</el-button>
      </div>
      <h1>住院工作站 · 住院病历助手</h1>
      <p>入院、床位、医嘱、护理、问病与电子病历一站式住院工作台。请选择您的岗位登录。</p>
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
        <el-collapse-item title="使用令牌登录" name="manual">
          <el-input
            v-model="manualToken"
            type="textarea"
            :rows="4"
            placeholder="粘贴登录令牌"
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
  grid-template-columns: 380px 1fr;
  align-items: stretch;
}
.login__brand {
  background: linear-gradient(160deg, #14532d, #1b7a43 55%, #2e9e5b);
  color: #fff;
  padding: 64px 44px;
  display: flex;
  flex-direction: column;
  justify-content: center;
}
.login__logo {
  width: 52px; height: 52px; border-radius: 14px;
  background: rgba(255,255,255,.16); display: grid; place-items: center;
  font-size: 30px; font-weight: 700; margin-bottom: 22px;
}
.login__brand h2 { margin: 0 0 8px; font-size: 30px; }
.login__brand p { margin: 0 0 28px; opacity: .85; }
.login__brand ul { margin: 0; padding-left: 18px; line-height: 2; opacity: .92; }
@media (max-width: 860px) {
  .login { grid-template-columns: 1fr; }
  .login__brand { padding: 32px 24px; }
}

.login__panel {
  width: min(920px, 100%);
  margin: auto;
  padding: 32px 40px;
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
  padding: 18px;
  transition: border-color .15s, box-shadow .15s, transform .15s;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface);
  cursor: pointer;
}

.login__card:hover { border-color: #2e9e5b; box-shadow: 0 6px 18px rgba(20,83,45,.12); transform: translateY(-2px); }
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
