<template>
  <div class="app-shell" :data-shell-theme="shellTheme">
    <aside class="sidebar">
      <div class="sidebar-header">
        <div class="sidebar-logo">+</div>
        <div class="sidebar-title-group">
          <h1>住院病历助手</h1>
          <p>真实医院闭环版 · v0.2</p>
        </div>
      </div>

      <nav class="sidebar-nav" aria-label="住院域导航">
        <div class="nav-label">{{ currentNavGroup.label }}</div>
        <router-link
          v-for="item in currentNavGroup.items"
          :key="item.id"
          :to="item.to"
          class="nav-item"
          :class="{ active: route.meta.navId === item.id }"
        >
          <el-icon :size="17"><component :is="item.icon" /></el-icon>
          <span>{{ item.label }}</span>
          <span v-if="item.badge && item.badge > 0" class="nav-badge">{{ item.badge }}</span>
        </router-link>

        <div class="nav-label" style="margin-top: 12px">演示视角快速切换</div>
        <button
          v-for="r in roleSwitchers"
          :key="r.role"
          type="button"
          class="nav-item"
          :class="{ active: auth.user.role === r.role }"
          @click="switchRole(r.role, r.home)"
        >
          <el-icon :size="16"><Switch /></el-icon>
          <span>{{ r.label }}</span>
        </button>
      </nav>

      <div class="sidebar-footer">
        <el-tag size="small" type="info" effect="plain" style="width: 100%; justify-content: center">
          纯前端 Mock · 真实场景增强
        </el-tag>
      </div>
    </aside>

    <div class="main-area">
      <!-- 全局常驻危急值预警条 -->
      <div v-if="activeCritical" class="critical-banner" role="alert">
        <div class="critical-left">
          <span class="badge badge-danger">危急值报告</span>
          <strong>{{ activeCritical.bedCode }}床 {{ activeCritical.patientName }}</strong>
          <span class="mono">{{ activeCritical.itemName }} {{ activeCritical.valueText }}</span>
          <span class="critical-time">参考 {{ activeCritical.refRange }} · 已过 {{ activeCritical.elapsedMinutes }} 分钟</span>
        </div>
        <el-button size="small" type="danger" @click="openCriticalModal">
          限时签收并处置
        </el-button>
      </div>

      <header class="top-header">
        <span class="page-title">{{ route.meta.title || '住院工作台' }}</span>
        <span class="breadcrumb">/ {{ inpatient.wardName }}</span>
        <div class="header-spacer"></div>

        <el-popover
          v-if="route.meta.shellTheme !== 'admin'"
          v-model:visible="patientPopoverVisible"
          placement="bottom-end"
          :width="390"
          trigger="click"
          popper-class="patient-switcher-popper"
          @show="refreshSwitchablePatients"
        >
          <template #reference>
            <button type="button" class="patient-banner-btn" :title="'点击快速切换在院患者'">
              <span class="pb-avatar">{{ inpatient.patientName.slice(0, 1) }}</span>
              <span class="pb-main">
                <span class="pb-top">
                  <strong class="pb-name">{{ inpatient.patientName }}</strong>
                  <span class="badge badge-info mono">{{ inpatient.bedCode }}床</span>
                  <span v-if="inpatient.allergies.length" class="badge badge-danger pb-allergy">
                    过敏：{{ inpatient.allergies[0] }}
                  </span>
                </span>
                <span class="pb-sub mono">{{ inpatient.admissionNo }} · {{ inpatient.diagnosis }}</span>
              </span>
              <span class="pb-switch-hint">切换 ▾</span>
            </button>
          </template>

          <div class="ps-panel">
            <div class="ps-header">
              <strong>快速切换在院患者</strong>
              <span class="mono ps-count">{{ filteredPatients.length }} 人</span>
            </div>
            <el-input
              v-model="patientQuery"
              size="small"
              clearable
              placeholder="搜索姓名 / 床位号 / 住院号 / 诊断"
              style="margin-bottom: 10px"
            />
            <div class="ps-card-list">
              <button
                v-for="p in filteredPatients"
                :key="p.admissionNo || p.id"
                type="button"
                class="ps-card"
                :class="{ current: p.admissionNo === inpatient.admissionNo }"
                @click="selectGlobalPatient(p)"
              >
                <span class="ps-card-avatar" :class="`av-${severityClass(p.severity)}`">
                  {{ p.patientName.slice(0, 1) }}
                </span>
                <span class="ps-card-body">
                  <span class="ps-card-row">
                    <strong>{{ p.patientName }}</strong>
                    <span class="ps-card-meta">{{ p.gender }}/{{ p.age }}岁</span>
                    <span class="badge badge-info mono">{{ p.bedCode || '待分床' }}</span>
                    <span class="badge" :class="severityBadge(p.severity)">{{ SEVERITY_LABEL[p.severity] }}</span>
                    <span v-if="p.admissionNo === inpatient.admissionNo" class="ps-current-tag">当前</span>
                  </span>
                  <span class="ps-card-diag">{{ p.diagnosis }}</span>
                  <span class="ps-card-foot mono">
                    <span>{{ p.admissionNo }}</span>
                    <span v-if="p.allergies && p.allergies.length" class="ps-card-allergy">
                      过敏：{{ p.allergies.join('、') }}
                    </span>
                  </span>
                </span>
              </button>
              <div v-if="!filteredPatients.length" class="ps-empty">未找到匹配的在院患者</div>
            </div>
          </div>
        </el-popover>

        <div class="user-info">
          <div class="user-avatar">{{ auth.user.name.slice(0, 1) }}</div>
          <div>
            <div class="user-name">{{ auth.user.name }}</div>
            <div class="user-role">{{ auth.user.roleLabel }} · {{ auth.user.department }}</div>
          </div>
        </div>
      </header>

      <main class="main-content">
        <slot />
      </main>
    </div>

    <el-dialog v-model="cvVisible" title="危急值限时签收与处置闭环" width="480px">
      <template v-if="activeCritical">
        <div class="cv-detail mono">
          <div><strong>患者：</strong>{{ activeCritical.bedCode }}床 {{ activeCritical.patientName }}（{{ activeCritical.admissionNo }}）</div>
          <div><strong>危急项：</strong>{{ activeCritical.itemName }} = <span style="color: var(--danger); font-weight: 700">{{ activeCritical.valueText }}</span></div>
          <div><strong>参考值：</strong>{{ activeCritical.refRange }} · 报告时间 {{ activeCritical.reportedAt }}</div>
        </div>
        <el-form label-width="88px" style="margin-top: 14px">
          <el-form-item label="处置措施">
            <el-input v-model="cvActionNote" type="textarea" :rows="3" />
          </el-form-item>
        </el-form>
        <p style="font-size: 12px; color: var(--muted)">
          确认后危急值状态将关闭（CLOSED），并自动将处置记录写入该患者「首次病程记录」草稿中留痕。
        </p>
      </template>
      <template #footer>
        <el-button @click="cvVisible = false">暂不处理</el-button>
        <el-button type="danger" @click="submitCriticalAck">签收处置并写入病程</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useInpatientApi } from '@/composables/useInpatient'
import { useAuthStore } from '@/stores/auth'
import { useInpatientContextStore } from '@/stores/inpatientContext'
import { useNursingQueueStore } from '@/stores/nursingQueue'
import { SEVERITY_LABEL, type AdmissionRecord, type CriticalValueAlert, type UserRole } from '@/types'

const route = useRoute()
const router = useRouter()
const api = useInpatientApi()
const auth = useAuthStore()
const inpatient = useInpatientContextStore()
const nursingQueue = useNursingQueueStore()

const criticalValues = ref<CriticalValueAlert[]>([])
const admissions = ref<AdmissionRecord[]>([])
const patientPopoverVisible = ref(false)
const patientQuery = ref('')
const cvVisible = ref(false)
const cvActionNote = ref('已电话复核 LIS 标本无溶血，急予心电监护、复查电解质及降钾处置方案。')

const activeCritical = computed(() => criticalValues.value.find((c) => c.status === 'UNACKED') || null)

const switchablePatients = computed(() => {
  const seen = new Set<string>()
  return admissions.value.filter((a) => {
    if (!a.admissionNo || seen.has(a.admissionNo)) return false
    if (a.status !== 'ADMITTED' && a.status !== 'WAIT_BED') return false
    seen.add(a.admissionNo)
    return true
  })
})

const filteredPatients = computed(() => {
  const q = patientQuery.value.trim().toLowerCase()
  if (!q) return switchablePatients.value
  return switchablePatients.value.filter((p) => {
    const text = `${p.patientName} ${p.bedCode || ''} ${p.admissionNo || ''} ${p.diagnosis || ''}`.toLowerCase()
    return text.includes(q)
  })
})

function severityClass(s: AdmissionRecord['severity']) {
  if (s === 'CRITICAL') return 'critical'
  if (s === 'SERIOUS') return 'serious'
  return 'stable'
}

function severityBadge(s: AdmissionRecord['severity']) {
  if (s === 'CRITICAL') return 'badge-danger'
  if (s === 'SERIOUS') return 'badge-warning'
  return 'badge-success'
}

async function refreshSwitchablePatients() {
  admissions.value = await api.getAdmissions()
}

function selectGlobalPatient(p: AdmissionRecord) {
  if (!p.admissionNo) return
  inpatient.setPatient({
    admissionNo: p.admissionNo,
    patientName: p.patientName,
    wardName: p.wardName,
    bedCode: p.bedCode,
    diagnosis: p.diagnosis,
    allergies: p.allergies || [],
  })
  patientPopoverVisible.value = false
  patientQuery.value = ''
  const match = route.path.match(/^\/inpatient\/patients\/[^/]+\/([^/]+)$/)
  if (match) {
    router.replace(`/inpatient/patients/${p.admissionNo}/${match[1]}`)
  }
  ElMessage.success(`已切换当前患者：${p.patientName}（${p.bedCode || '待分床'}）`)
}

const shellTheme = computed(() =>
  auth.user.role === 'ADMIN' || auth.user.role === 'QC_OFFICER' || route.meta.shellTheme === 'admin' ? 'admin' : 'doctor',
)

const roleSwitchers: Array<{ role: UserRole; label: string; home: string }> = [
  { role: 'RESIDENT', label: '住院医师', home: '/inpatient/workbench' },
  { role: 'ATTENDING', label: '主治医师', home: '/inpatient/workbench' },
  { role: 'CHIEF', label: '主任 / 科主任', home: '/inpatient/workbench' },
  { role: 'HEAD_NURSE', label: '护士长', home: '/inpatient/beds' },
  { role: 'NURSE', label: '责任护士', home: '/inpatient/nursing/tasks' },
  { role: 'QC_OFFICER', label: '质控 / 院感', home: '/inpatient/qc' },
  { role: 'ADMIN', label: '系统管理员', home: '/inpatient/admin/config' },
]

const currentNavGroup = computed(() => {
  const admNo = inpatient.admissionNo || 'IP20261219001'
  const role = auth.user.role
  if (role === 'ADMIN') {
    return {
      label: '系统运维与配置',
      items: [
        { id: 'admin-config', label: '模板 / 路径 / RAG 配置', to: '/inpatient/admin/config', icon: 'Setting', badge: 0 },
        { id: 'archives', label: '版本与留痕审计', to: `/inpatient/patients/${admNo}/archives`, icon: 'FolderChecked', badge: 0 },
        { id: 'share-summary', label: '摘要引用（J-01/J-05）', to: '/inpatient/share-summary', icon: 'Share', badge: 0 },
      ],
    }
  }
  if (role === 'QC_OFFICER') {
    return {
      label: '质控与院感管理',
      items: [
        { id: 'qc', label: '院感与质控抽检', to: '/inpatient/qc', icon: 'DataAnalysis', badge: 0 },
        { id: 'emr', label: '病历抽检与退回', to: `/inpatient/patients/${admNo}/emr`, icon: 'EditPen', badge: 2 },
        { id: 'archives', label: '版本与留痕审计', to: `/inpatient/patients/${admNo}/archives`, icon: 'FolderChecked', badge: 0 },
        { id: 'share-summary', label: '摘要引用（J-01/J-05）', to: '/inpatient/share-summary', icon: 'Share', badge: 0 },
        { id: 'beds', label: '隔离床位监控', to: '/inpatient/beds', icon: 'Grid', badge: 0 },
      ],
    }
  }
  if (role === 'HEAD_NURSE' || role === 'NURSE') {
    return {
      label: role === 'HEAD_NURSE' ? '护士长统筹工作站' : '责任护士工作站',
      items: [
        ...(role === 'HEAD_NURSE'
          ? [{ id: 'admissions', label: '申请接收 / 绿通', to: '/inpatient/admissions', icon: 'DocumentAdd', badge: 1 }]
          : []),
        { id: 'beds', label: '病区床位与转床', to: '/inpatient/beds', icon: 'Grid', badge: 0 },
        { id: 'orders', label: '医嘱校对与驳回', to: `/inpatient/patients/${admNo}/orders`, icon: 'Stamp', badge: 1 },
        { id: 'nursing-tasks', label: '护理任务与双核', to: '/inpatient/nursing/tasks', icon: 'List', badge: nursingQueue.pendingCount },
        { id: 'handover', label: 'SBAR 交接班', to: '/inpatient/handover', icon: 'Switch', badge: 0 },
        { id: 'discharge', label: '出院与结算核对', to: `/inpatient/patients/${admNo}/discharge`, icon: 'Checked', badge: 0 },
        ...(role === 'HEAD_NURSE'
          ? [{ id: 'qc', label: '院感与质控抽检', to: '/inpatient/qc', icon: 'DataAnalysis', badge: 0 }]
          : []),
      ],
    }
  }
  return {
    label: role === 'CHIEF' ? '科主任工作站' : role === 'ATTENDING' ? '主治医师工作站' : '住院医师工作站',
    items: [
      { id: 'workbench', label: '今日工作台', to: '/inpatient/workbench', icon: 'DataBoard', badge: 0 },
      { id: 'admissions', label: '申请与在院', to: '/inpatient/admissions', icon: 'DocumentAdd', badge: 1 },
      { id: 'orders', label: '医嘱与 AI 意图', to: `/inpatient/patients/${admNo}/orders`, icon: 'MagicStick', badge: 0 },
      { id: 'emr', label: role === 'RESIDENT' ? '病历起草与提交' : '病历审签与归档', to: `/inpatient/patients/${admNo}/emr`, icon: 'EditPen', badge: 2 },
      { id: 'archives', label: '留痕对比与审计', to: `/inpatient/patients/${admNo}/archives`, icon: 'FolderChecked', badge: 0 },
      { id: 'share-summary', label: '门诊/转科/转院引用', to: '/inpatient/share-summary', icon: 'Share', badge: 0 },
      { id: 'handover', label: 'SBAR 交接班', to: '/inpatient/handover', icon: 'Switch', badge: 0 },
      { id: 'qc', label: '院感与质控抽检', to: '/inpatient/qc', icon: 'DataAnalysis', badge: 0 },
      { id: 'discharge', label: '多类型出院与结算', to: `/inpatient/patients/${admNo}/discharge`, icon: 'Checked', badge: 0 },
      { id: 'beds', label: '床位看板', to: '/inpatient/beds', icon: 'Grid', badge: 0 },
      { id: 'nursing-tasks', label: '护理任务', to: '/inpatient/nursing/tasks', icon: 'List', badge: nursingQueue.pendingCount },
    ],
  }
})

function switchRole(role: UserRole, home: string) {
  auth.loginAsRole(role)
  router.push(home)
}

function openCriticalModal() {
  cvVisible.value = true
}

async function submitCriticalAck() {
  if (!activeCritical.value) return
  await api.ackCriticalValue(activeCritical.value.id, cvActionNote.value, auth.user.name)
  criticalValues.value = await api.getCriticalValues()
  cvVisible.value = false
  ElMessage.success('危急值已签收闭环，并已自动写入「首次病程记录」草稿')
}

onMounted(async () => {
  const [cvs, adms] = await Promise.all([api.getCriticalValues(), api.getAdmissions()])
  criticalValues.value = cvs
  admissions.value = adms
})
</script>

<style scoped>
.critical-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 8px 24px;
  background: color-mix(in oklch, var(--danger) 10%, var(--surface));
  border-bottom: 1px solid color-mix(in oklch, var(--danger) 30%, var(--border));
  font-size: 13px;
  flex-shrink: 0;
}
.critical-left { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; color: var(--fg); }
.critical-time { font-size: 12px; color: var(--danger); }
.cv-detail {
  padding: 12px;
  border-radius: 8px;
  background: var(--bg);
  border: 1px solid var(--border);
  font-size: 12px;
  display: grid;
  gap: 4px;
}
.patient-banner-btn {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  padding: 5px 12px 5px 6px;
  border-radius: 999px;
  border: 1px solid color-mix(in oklch, var(--accent) 32%, var(--border));
  background: color-mix(in oklch, var(--accent) 5%, var(--surface));
  color: var(--fg);
  cursor: pointer;
  transition: all 0.16s ease;
  font-family: inherit;
  text-align: left;
  max-width: 520px;
}
.patient-banner-btn:hover {
  border-color: var(--accent);
  background: color-mix(in oklch, var(--accent) 10%, var(--surface));
  box-shadow: 0 2px 8px color-mix(in oklch, var(--accent) 16%, transparent);
}
.pb-avatar {
  width: 28px;
  height: 28px;
  border-radius: 99px;
  background: var(--accent);
  color: #fff;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 13px;
  font-weight: 700;
  flex-shrink: 0;
}
.pb-main {
  display: flex;
  flex-direction: column;
  min-width: 0;
  line-height: 1.22;
}
.pb-top {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-wrap: nowrap;
}
.pb-name {
  font-size: 13px;
  font-weight: 700;
  white-space: nowrap;
}
.pb-allergy {
  max-width: 150px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.pb-sub {
  font-size: 10.5px;
  color: var(--muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  max-width: 340px;
}
.pb-switch-hint {
  font-size: 11px;
  font-weight: 600;
  color: var(--accent);
  padding: 2px 7px;
  border-radius: 99px;
  background: color-mix(in oklch, var(--accent) 12%, var(--surface));
  white-space: nowrap;
  flex-shrink: 0;
}
.ps-panel {
  padding: 2px 0;
}
.ps-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 8px;
  font-size: 13px;
}
.ps-count {
  font-size: 11px;
  color: var(--muted);
}
.ps-card-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 300px;
  overflow-y: auto;
}
.ps-card {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  width: 100%;
  padding: 8px 10px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--surface);
  color: var(--fg);
  text-align: left;
  cursor: pointer;
  transition: all 0.14s ease;
  font-family: inherit;
}
.ps-card:hover {
  border-color: color-mix(in oklch, var(--accent) 55%, var(--border));
  background: color-mix(in oklch, var(--accent) 5%, var(--surface));
}
.ps-card.current {
  border-color: var(--accent);
  background: color-mix(in oklch, var(--accent) 8%, var(--surface));
}
.ps-card-avatar {
  width: 30px;
  height: 30px;
  border-radius: 99px;
  color: #fff;
  font-weight: 700;
  font-size: 13px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  margin-top: 2px;
}
.ps-card-avatar.av-stable { background: oklch(54% 0.13 158); }
.ps-card-avatar.av-serious { background: oklch(62% 0.15 62); }
.ps-card-avatar.av-critical { background: oklch(55% 0.19 25); }
.ps-card-body {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
  flex: 1;
}
.ps-card-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 13px;
}
.ps-card-meta {
  font-size: 11px;
  color: var(--muted);
}
.ps-current-tag {
  margin-left: auto;
  font-size: 10px;
  font-weight: 700;
  color: var(--accent);
  padding: 1px 6px;
  border-radius: 99px;
  background: color-mix(in oklch, var(--accent) 14%, var(--surface));
}
.ps-card-diag {
  font-size: 11.5px;
  color: var(--fg);
  opacity: 0.85;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.ps-card-foot {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 10.5px;
  color: var(--muted);
  flex-wrap: wrap;
}
.ps-card-allergy {
  color: var(--danger);
  font-weight: 600;
}
.ps-empty {
  text-align: center;
  padding: 18px 0;
  font-size: 12px;
  color: var(--muted);
}
</style>
