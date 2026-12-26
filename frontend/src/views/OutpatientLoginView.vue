<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { OUTPATIENT_LOGIN_ROLES, type RoleCode, type WorkstationMode } from '@/types/api'
import { homePathFor, useAuthStore } from '@/stores/auth'
import { useDemoAuth } from '@/composables/useDemoAuth'
import { JwtRejected, parseAccessToken } from '@/utils/jwt'
import { outpatientManualTokenError } from '@/utils/workstation'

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
  <main class="login-page">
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
              <p>以门诊医生身份进入候诊队列、结构化问病与临床安全副驾。住院职级不作为门诊登录类型。</p>
            </div>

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
  min-height: 100dvh;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: clamp(12px, 3vw, 28px);
  background: var(--bg);
}

.login-container {
  width: 100%;
  max-width: 1080px;
  min-width: 0;
}

.login-split {
  display: grid;
  grid-template-columns: 1fr 1fr;
  min-height: 640px;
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
  background: linear-gradient(135deg, oklch(56% 0.14 150) 0%, oklch(48% 0.13 152) 55%, oklch(40% 0.11 155) 100%);
}

.brand-bg::before {
  content: '';
  position: absolute;
  inset: 0;
  background:
    radial-gradient(ellipse at 20% 30%, oklch(80% 0.12 140 / 0.22) 0%, transparent 60%),
    radial-gradient(ellipse at 80% 70%, oklch(90% 0.06 150 / 0.12) 0%, transparent 50%);
}

.brand-content {
  position: relative;
  z-index: 1;
  width: 100%;
  max-width: 440px;
  color: #fff;
}

.brand-logo {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 42px;
  font-size: 18px;
  font-weight: 700;
  opacity: 0.96;
}

.brand-logo-mark {
  width: 30px;
  height: 30px;
  display: grid;
  place-items: center;
  border-radius: 8px;
  background: rgba(255, 255, 255, 0.16);
  font: 700 18px/1 var(--font-display);
}

.brand-kicker {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 14px;
  color: rgba(255, 255, 255, 0.74);
  font-size: 11px;
  letter-spacing: 0.14em;
}

.brand-kicker::before {
  content: '';
  width: 20px;
  height: 1px;
  background: rgba(255, 255, 255, 0.55);
}

.brand-title {
  margin: 0 0 12px;
  color: #fff;
  font-size: 32px;
  font-weight: 600;
  line-height: 1.35;
  letter-spacing: 0.02em;
}

.brand-desc {
  margin: 0 0 36px;
  font-size: 14px;
  line-height: 1.65;
  opacity: 0.82;
}

.brand-features {
  display: flex;
  flex-direction: column;
  gap: 16px;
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
  background: rgba(255, 255, 255, 0.13);
  color: #fff;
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
  padding: clamp(28px, 5vw, 44px) clamp(22px, 4vw, 40px);
  background: var(--surface);
}

.form-card {
  width: 100%;
  max-width: 400px;
  min-width: 0;
}

.form-header {
  margin-bottom: 22px;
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

.form-header h2 {
  margin: 0 0 8px;
  font-size: 21px;
  font-weight: 700;
  color: var(--fg);
}

.form-header p {
  margin: 0 auto;
  max-width: 330px;
  color: var(--muted);
  font-size: 13px;
  line-height: 1.6;
}

.role-grid {
  display: grid;
  gap: 10px;
  margin-bottom: 16px;
}

.role-card {
  display: flex;
  align-items: center;
  gap: 12px;
  width: 100%;
  padding: 12px 14px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface);
  color: var(--fg);
  text-align: left;
  cursor: pointer;
  transition: border-color 0.15s, background 0.15s, box-shadow 0.15s, transform 0.05s;
}

.role-card:hover:not(:disabled) {
  border-color: var(--accent);
  background: var(--accent-light);
  box-shadow: var(--shadow-sm);
}

.role-card:active:not(:disabled) {
  transform: translateY(1px);
}

.role-card:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.role-avatar {
  width: 34px;
  height: 34px;
  flex: 0 0 auto;
  display: grid;
  place-items: center;
  border-radius: 10px;
  background: var(--accent-soft);
  color: var(--accent);
  font: 600 14px/1 var(--font-display);
}

.role-meta {
  display: grid;
  gap: 3px;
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
  margin-top: 4px;
}

.login-footer {
  display: flex;
  justify-content: center;
  margin-top: 20px;
  padding-top: 18px;
  border-top: 1px solid var(--border);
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
    padding: 30px 26px 28px;
  }

  .brand-logo {
    margin-bottom: 22px;
  }

  .brand-title {
    font-size: 26px;
  }

  .brand-desc {
    margin-bottom: 22px;
  }

  .brand-features {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 12px;
  }

  .form-side {
    padding: 30px 24px 36px;
  }
}

@media (max-width: 480px) {
  .brand-features {
    grid-template-columns: 1fr;
  }

  .brand-title {
    font-size: 23px;
  }
}

@media (prefers-reduced-motion: reduce) {
  .feature-item {
    animation: none;
    opacity: 1;
  }
}
</style>
