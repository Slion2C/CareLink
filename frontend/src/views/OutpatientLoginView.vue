<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { OUTPATIENT_LOGIN_ROLES, type RoleCode, type WorkstationMode } from '@/types/api'
import { homePathFor, useAuthStore } from '@/stores/auth'
import { useDemoAuth } from '@/composables/useDemoAuth'
import { useRealAuth, type RealLoginSession } from '@/composables/useRealAuth'
import RealLoginForm from '@/components/RealLoginForm.vue'
import { JwtRejected, parseAccessToken } from '@/utils/jwt'
import { outpatientManualTokenError } from '@/utils/workstation'
import './OutpatientLoginView.styles.scss'

const ROLE_LABEL: Record<RoleCode, string> = {
  RESIDENT: '住院医师 · 门诊坐诊',
  ATTENDING: '主治医师 · 门诊坐诊',
  CHIEF: '主任医师 · 门诊坐诊',
  DOCTOR: '门诊医生',
  EXAM_DOCTOR: '检查医生',
  PHARMACIST: '药师',
  NURSE: '护士',
  HEAD_NURSE: '护士长',
  QC_OFFICER: '质控员',
  ADMIN: '管理员',
}

const ROLE_HINT: Record<RoleCode, string> = {
  RESIDENT: '门诊接诊、过敏史、检查检验、处方与门诊病历',
  ATTENDING: '门诊接诊、过敏史、检查检验、处方与门诊病历',
  CHIEF: '门诊接诊、过敏史、检查检验、处方与门诊病历',
  DOCTOR: '门诊接诊、过敏史、检查检验、处方与门诊病历',
  EXAM_DOCTOR: '',
  PHARMACIST: '',
  NURSE: '',
  HEAD_NURSE: '',
  QC_OFFICER: '',
  ADMIN: '',
}

const FEATURES = [
  {
    icon: '<svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.5"><rect x="3" y="3" width="14" height="14" rx="2"/><path d="M3 8h14M8 3v14"/></svg>',
    title: '候诊叫号队列',
    desc: '当日候诊、代签到、叫下一位与过号重呼',
  },
  {
    icon: '<svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.5"><path d="M10 2v16M2 10h16"/><circle cx="10" cy="10" r="8"/></svg>',
    title: '过敏史红线风控',
    desc: 'UNKNOWN 醒目阻断、待核/已确认过敏原速览',
  },
  {
    icon: '<svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.5"><path d="M4 3h12a1 1 0 0 1 1 1v12a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1z"/><path d="M7 7h6M7 11h6M7 15h4"/></svg>',
    title: 'AI 结构化问病与门诊病历',
    desc: '6 项生命体征、一般情况与重点查体规范记录',
  },
  {
    icon: '<svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.5"><path d="M3 5h14v10H3z"/><path d="M7 9h6M7 12h4"/></svg>',
    title: '检查检验与处方闭环',
    desc: '缴费核验、分项签到、相互作用警示与受控归档',
  },
]

const auth = useAuthStore()
const demo = useDemoAuth()
const realAuth = useRealAuth()

const loginSubtitle = computed(() => {
  switch (realAuth.display.value) {
    case 'unified':
      return '请前往统一登录入口登录，登录成功后将自动进入门诊医生站。'
    case 'real':
      return '请使用您的账号和密码登录门诊医生站，进入候诊队列、结构化问病与临床安全副驾。'
    case 'unavailable':
      return '当前暂无法登录门诊医生站，请联系管理员。'
    case 'loading':
      return '正在确认登录方式，请稍候。'
    default:
      return '以门诊医生身份进入候诊队列、结构化问病与临床安全副驾。住院职级不作为门诊登录类型。'
  }
})

onMounted(() => {
  void realAuth.loadMode()
})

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
    ElMessage.error(demo.errorMessage.value || '门诊登录失败，请重试')
  }
}

function loginWithRealSession(session: RealLoginSession) {
  auth.setSession({
    userId: session.userId,
    username: session.username,
    roles: session.roles,
    token: session.token,
    wardIds: session.wardIds,
    departmentId: session.departmentId,
    workspace: 'OUTPATIENT',
  })
  void goNext(session.roles, 'OUTPATIENT')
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

function goUnifiedLogin() {
  if (!realAuth.goUnifiedLogin()) {
    ElMessage.error('统一登录入口暂不可用，请联系管理员')
  }
}

function goInpatientLogin() {
  void router.push('/login')
}
</script>

<template>
  <main class="login-page login-page--outpatient">
    <div class="login-container">
      <div class="login-split">
        <aside class="brand-side">
          <div class="brand-bg"></div>
          <div class="brand-content">
            <div class="brand-logo">
              <span class="brand-logo-mark" aria-hidden="true">+</span>
              <span>CareLink · 门诊医生站</span>
            </div>
            <span class="brand-kicker">OUTPATIENT WORKSTATION</span>
            <h1 class="brand-title">AI 辅助，<br />精准问诊</h1>
            <p class="brand-desc">
              以门诊医生身份登录，仅包含候诊叫号、过敏史、检查检验、处方与门诊病历功能，不包含住院功能。
            </p>
            <div class="brand-features" aria-label="门诊医生站能力">
              <div
                v-for="(item, index) in FEATURES"
                :key="item.title"
                class="feature-item"
                :style="{ animationDelay: `${0.1 * (index + 1)}s` }"
              >
                <span class="feature-icon" v-html="item.icon"></span>
                <div>
                  <div class="feature-title">{{ item.title }}</div>
                  <div class="feature-desc">{{ item.desc }}</div>
                </div>
              </div>
            </div>
          </div>
        </aside>

        <section class="form-side">
          <div class="form-card">
            <div class="form-header">
              <div class="workspace-context">
                <span class="context-mark" aria-hidden="true">门</span>
                <span>门诊医生站</span>
              </div>
              <h2>门诊医生站 · 门诊接诊与病历助手</h2>
              <p>{{ loginSubtitle }}</p>
            </div>

            <el-alert
              v-if="realAuth.modeErrorMessage.value"
              type="warning"
              show-icon
              :closable="false"
              :title="realAuth.modeErrorMessage.value"
              style="margin-bottom: 16px"
            />

            <p v-if="realAuth.display.value === 'loading'" role="status">正在确认登录方式，请稍候…</p>

            <div v-else-if="realAuth.display.value === 'unified'" class="unified-login">
              <el-alert
                type="info"
                show-icon
                :closable="false"
                title="本工作台已接入统一登录，请在统一登录入口完成登录，成功后将自动跳转回本工作台。"
                style="margin-bottom: 16px"
              />
              <el-button type="primary" size="large" @click="goUnifiedLogin">
                前往统一登录
              </el-button>
            </div>

            <RealLoginForm
              v-else-if="realAuth.display.value === 'real'"
              workstation="OUTPATIENT"
              @success="loginWithRealSession"
            />

            <el-alert
              v-else-if="realAuth.display.value === 'unavailable'"
              type="error"
              show-icon
              :closable="false"
              title="当前登录方式暂不可用，请联系管理员开通或稍后重试。"
            />

            <template v-else>
            <div class="role-grid">
              <button
                v-for="role in OUTPATIENT_LOGIN_ROLES"
                :key="role"
                type="button"
                class="role-card"
                :disabled="demo.loading.value"
                @click="loginAs(role)"
              >
                <span class="role-avatar" aria-hidden="true">{{ ROLE_LABEL[role].slice(0, 1) }}</span>
                <span class="role-meta">
                  <strong>{{ ROLE_LABEL[role] }}</strong>
                  <small>{{ ROLE_HINT[role] }}</small>
                </span>
              </button>
            </div>

            <el-collapse v-model="manualOpen" class="manual-collapse">
              <el-collapse-item title="手动输入联调 JWT" name="manual">
                <el-input
                  v-model="manualToken"
                  type="textarea"
                  :rows="4"
                  placeholder="粘贴门诊医生专用 JWT（Bearer 后面的部分），不会写入地址栏"
                />
                <el-button style="margin-top: 12px" type="primary" @click="loginWithToken">
                  使用该令牌登录
                </el-button>
              </el-collapse-item>
            </el-collapse>
            </template>

            <div class="login-footer">
              <el-button plain @click="goInpatientLogin">前往住院工作站登录</el-button>
            </div>
          </div>
        </section>
      </div>
    </div>
  </main>
</template>

<style scoped>
.login-page {
  min-height: 100vh;
  min-height: 100dvh;
  display: flex;
  align-items: center;
  justify-content: center;
}
.login-page .role-card:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}
@media (max-width: 860px) {
  .login-page {
    align-items: flex-start;
  }
}
@media (prefers-reduced-motion: reduce) {
  .login-page .feature-item {
    animation: none;
    opacity: 1;
  }
}
</style>
