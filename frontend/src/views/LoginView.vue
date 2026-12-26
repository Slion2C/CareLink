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
  <main class="login-page">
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
              <p>入院、床位、医嘱、护理、问病与电子病历一站式住院工作台。请选择您的岗位登录。</p>
            </div>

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
  padding: clamp(12px, 3vw, 28px);
  background:
    radial-gradient(ellipse at 12% 8%, oklch(92% 0.035 150 / 0.55) 0%, transparent 48%),
    radial-gradient(ellipse at 88% 92%, oklch(94% 0.025 165 / 0.45) 0%, transparent 50%),
    var(--bg);
}

.login-container {
  width: 100%;
  max-width: 1120px;
  min-width: 0;
}

.login-split {
  display: grid;
  grid-template-columns: minmax(0, 0.96fr) minmax(0, 1.04fr);
  min-height: 660px;
  overflow: hidden;
  border: 1px solid var(--border);
  border-radius: var(--radius-xl, 20px);
  background: var(--surface);
  box-shadow: var(--shadow-lg);
}

.brand-side {
  position: relative;
  display: flex;
  align-items: center;
  padding: 44px 40px;
  overflow: hidden;
}

.brand-bg {
  position: absolute;
  inset: 0;
  background: linear-gradient(
    140deg,
    oklch(38% 0.095 158) 0%,
    oklch(32% 0.085 160) 52%,
    oklch(26% 0.07 164) 100%
  );
}

.brand-bg::before {
  content: '';
  position: absolute;
  inset: 0;
  background:
    radial-gradient(ellipse at 18% 24%, oklch(78% 0.10 152 / 0.18) 0%, transparent 58%),
    radial-gradient(ellipse at 84% 78%, oklch(88% 0.05 160 / 0.10) 0%, transparent 52%);
}

.brand-content {
  position: relative;
  z-index: 1;
  width: 100%;
  max-width: 450px;
  color: oklch(97% 0.01 150);
}

.brand-logo {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 38px;
  font-size: 17px;
  font-weight: 700;
  opacity: 0.96;
}

.brand-logo-mark {
  width: 30px;
  height: 30px;
  display: grid;
  place-items: center;
  border-radius: 9px;
  background: oklch(100% 0 0 / 0.14);
  border: 1px solid oklch(100% 0 0 / 0.18);
  font: 700 18px/1 var(--font-display);
}

.brand-kicker {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 14px;
  color: oklch(92% 0.02 150 / 0.72);
  font-size: 11px;
  letter-spacing: 0.14em;
}

.brand-kicker::before {
  content: '';
  width: 20px;
  height: 1px;
  background: oklch(100% 0 0 / 0.5);
}

.brand-title {
  margin: 0 0 12px;
  color: oklch(98% 0.008 150);
  font-size: 31px;
  font-weight: 600;
  line-height: 1.35;
  letter-spacing: 0.02em;
}

.brand-desc {
  margin: 0 0 32px;
  font-size: 13px;
  line-height: 1.7;
  opacity: 0.82;
}

.brand-features {
  display: flex;
  flex-direction: column;
  gap: 15px;
}

.feature-item {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  opacity: 0;
  animation: fadeInUp 0.45s var(--ease-out, ease-out) forwards;
}

@keyframes fadeInUp {
  from {
    opacity: 0;
    transform: translateY(10px);
  }
  to {
    opacity: 1;
    transform: translateY(0);
  }
}

.feature-icon {
  flex: 0 0 auto;
  width: 34px;
  height: 34px;
  display: grid;
  place-items: center;
  border-radius: 10px;
  background: oklch(100% 0 0 / 0.12);
  border: 1px solid oklch(100% 0 0 / 0.12);
  color: oklch(98% 0.008 150);
}

.feature-icon :deep(svg) {
  width: 18px;
  height: 18px;
}

.feature-title {
  font-size: 14px;
  font-weight: 600;
}

.feature-desc {
  margin-top: 2px;
  font-size: 12px;
  opacity: 0.72;
  line-height: 1.45;
}

.form-side {
  display: flex;
  align-items: center;
  justify-content: center;
  min-width: 0;
  padding: clamp(26px, 4.5vw, 42px) clamp(20px, 4vw, 38px);
  background: var(--surface);
}

.form-card {
  width: 100%;
  max-width: 450px;
  min-width: 0;
}

.form-header {
  margin-bottom: 20px;
  text-align: center;
}

.workspace-context {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 5px 10px 5px 6px;
  margin-bottom: 14px;
  border: 1px solid var(--border);
  border-radius: 999px;
  background: var(--accent-light);
  color: var(--accent);
  font-size: 12px;
  font-weight: 600;
}

.context-mark {
  width: 22px;
  height: 22px;
  display: grid;
  place-items: center;
  border-radius: 50%;
  background: var(--accent);
  color: #fff;
  font-size: 11px;
}

.form-header h1 {
  margin: 0 0 8px;
  font-size: 21px;
  font-weight: 700;
  color: var(--fg);
  line-height: 1.35;
}

.form-header p {
  margin: 0 auto;
  max-width: 350px;
  color: var(--muted);
  font-size: 13px;
  line-height: 1.6;
}

.role-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 9px;
  margin-bottom: 16px;
}

.role-card {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  min-width: 0;
  padding: 11px 12px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface);
  color: var(--fg);
  text-align: left;
  cursor: pointer;
  transition:
    border-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    background-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    box-shadow var(--duration-fast, 140ms) var(--ease-out, ease-out),
    transform var(--duration-fast, 140ms) var(--ease-out, ease-out);
}

.role-card:hover:not(:disabled) {
  border-color: var(--accent);
  background: var(--accent-light);
  box-shadow: var(--shadow-sm);
  transform: translateY(-1px);
}

.role-card:active:not(:disabled) {
  transform: translateY(1px);
}

.role-card:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

.role-card:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.role-avatar {
  width: 32px;
  height: 32px;
  flex: 0 0 auto;
  display: grid;
  place-items: center;
  border-radius: 9px;
  background: var(--accent-soft);
  color: var(--accent);
  font: 600 13px/1 var(--font-display);
}

.role-meta {
  display: grid;
  gap: 2px;
  min-width: 0;
}

.role-meta strong {
  font-size: 13px;
  color: var(--fg);
}

.role-meta small {
  color: var(--muted);
  font-size: 11px;
  line-height: 1.4;
}

.manual-collapse {
  margin-top: 2px;
}

.login-footer {
  display: flex;
  justify-content: center;
  margin-top: 18px;
  padding-top: 16px;
  border-top: 1px solid var(--border);
}

.login-footer :deep(.el-button):focus-visible,
.manual-collapse :deep(.el-button):focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

@media (max-width: 860px) {
  .login-page {
    align-items: flex-start;
  }

  .login-split {
    grid-template-columns: 1fr;
    min-height: auto;
  }

  .brand-side {
    padding: 28px 24px 26px;
  }

  .brand-logo {
    margin-bottom: 20px;
  }

  .brand-title {
    font-size: 25px;
  }

  .brand-desc {
    margin-bottom: 20px;
  }

  .brand-features {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 12px;
  }

  .form-side {
    padding: 28px 22px 34px;
  }
}

@media (max-width: 480px) {
  .login-page {
    padding: 8px;
  }

  .login-split {
    border-radius: var(--radius-lg);
  }

  .brand-side {
    padding: 24px 18px 22px;
  }

  .brand-features,
  .role-grid {
    grid-template-columns: 1fr;
  }

  .brand-title {
    font-size: 22px;
  }

  .form-header h1 {
    font-size: 19px;
  }
}

@media (prefers-reduced-motion: reduce) {
  .feature-item {
    animation: none;
    opacity: 1;
  }

  .role-card {
    transition: none;
  }
}
</style>
