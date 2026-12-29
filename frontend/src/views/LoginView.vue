<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { INPATIENT_LOGIN_ROLES, type RoleCode, type WorkstationMode } from '@/types/api'
import { homePathFor, useAuthStore } from '@/stores/auth'
import { useDemoAuth } from '@/composables/useDemoAuth'
import { useRealAuth, type RealLoginSession } from '@/composables/useRealAuth'
import RealLoginForm from '@/components/RealLoginForm.vue'
import { JwtRejected, parseAccessToken } from '@/utils/jwt'
import { inpatientManualTokenError } from '@/utils/workstation'
import './LoginView.styles.scss'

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

const FEATURES = [
  {
    icon: '<svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.5"><path d="M10 2.5 3 5.5v4.3c0 4 2.9 7.1 7 8 4.1-.9 7-4 7-8V5.5L10 2.5Z"/><path d="m7 10 2 2 4-4"/></svg>',
    title: '三级医师审签与质控门控',
    desc: '住院医师书写、主治审核、主任终审，质控退回与修订全程留痕',
  },
  {
    icon: '<svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.5"><path d="M4 3.5h12v13H4a1 1 0 0 1-1-1v-11a1 1 0 0 1 1-1Z"/><path d="M7 7h6M7 10.5h6M7 14h3"/></svg>',
    title: 'AI 病历起草与临床决策辅助',
    desc: '基于授权脱敏上下文生成草稿与建议，医生审阅确认后签名生效',
  },
  {
    icon: '<svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.5"><rect x="3" y="3" width="14" height="14" rx="2"/><path d="M3 8h14M8 3v14"/></svg>',
    title: '病区 CAD 床位与调配闭环',
    desc: '床位看板、预住院预留、转床与调配审批，状态实时可追溯',
  },
  {
    icon: '<svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.5"><path d="M10 2.5v15M2.5 10h15"/><circle cx="10" cy="10" r="7.5"/></svg>',
    title: '危急值处置与 SBAR 交接班',
    desc: '危急值限时签收升级、处置回写与结构化 SBAR 交班汇总',
  },
]

const auth = useAuthStore()
const demo = useDemoAuth()
const realAuth = useRealAuth()

const loginSubtitle = computed(() => {
  switch (realAuth.display.value) {
    case 'unified':
      return '请前往统一登录入口登录，登录成功后将自动进入本工作台。'
    case 'real':
      return '入院、床位、医嘱、护理、问病与电子病历一站式住院工作台。请使用您的账号和密码登录。'
    case 'unavailable':
      return '入院、床位、医嘱、护理、问病与电子病历一站式住院工作台。当前暂无法登录，请联系管理员。'
    case 'loading':
      return '入院、床位、医嘱、护理、问病与电子病历一站式住院工作台。正在确认登录方式，请稍候。'
    default:
      return '入院、床位、医嘱、护理、问病与电子病历一站式住院工作台。请选择您的岗位登录。'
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
    ElMessage.error(demo.errorMessage.value || '登录失败，请重试')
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
    workspace: 'INPATIENT',
  })
  void goNext(session.roles, 'INPATIENT')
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

function goUnifiedLogin() {
  if (!realAuth.goUnifiedLogin()) {
    ElMessage.error('统一登录入口暂不可用，请联系管理员')
  }
}

function goOutpatientLogin() {
  void router.push('/login/outpatient')
}

</script>

<template>
  <main class="login-page login-page--inpatient">
    <div class="login-container">
      <div class="login-split">
        <aside class="brand-side">
          <div class="brand-bg" aria-hidden="true"></div>
          <div class="brand-content">
            <div class="brand-logo">
              <span class="brand-logo-mark" aria-hidden="true">+</span>
              <span>CareLink · 住院病历助手</span>
            </div>
            <span class="brand-kicker">INPATIENT WORKSTATION</span>
            <h2 class="brand-title">沉静诊室，<br />全流程住院协同</h2>
            <p class="brand-desc">
              以住院工作人员身份登录，覆盖入院接收、床位管理、医嘱校对、护理任务、医生问病、电子病历质控与出院结算全流程。
            </p>
            <div class="brand-features" aria-label="住院工作站核心能力">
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
                <span class="context-mark" aria-hidden="true">住</span>
                <span>住院工作站</span>
              </div>
              <h1>住院工作站 · 住院病历助手</h1>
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
              workstation="INPATIENT"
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
                v-for="role in INPATIENT_LOGIN_ROLES"
                :key="role"
                type="button"
                class="role-card"
                :disabled="demo.loading.value"
                :aria-label="`${ROLE_LABEL[role]}：${ROLE_HINT[role]}`"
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
                  placeholder="粘贴住院工作站专用 JWT（Bearer 后面的部分），不会写入地址栏"
                />
                <el-button style="margin-top: 12px" type="primary" @click="loginWithToken">
                  使用该令牌登录
                </el-button>
              </el-collapse-item>
            </el-collapse>
            </template>

            <div class="login-footer">
              <el-button plain @click="goOutpatientLogin">前往门诊医生站登录</el-button>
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
