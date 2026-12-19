<template>
  <div class="workbench-page">
    <!-- 顶部 KPI 视觉卡 -->
    <div class="kpi-grid">
      <div class="kpi-card kpi-teal" @click="router.push('/inpatient/admissions')">
        <div class="kpi-top">
          <div class="kpi-icon icon-teal">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
              <path d="M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2" />
              <circle cx="9" cy="7" r="4" />
              <path d="M22 21v-2a4 4 0 0 0-3-3.87" />
              <path d="M16 3.13a4 4 0 0 1 0 7.75" />
            </svg>
          </div>
          <span class="badge badge-info">呼吸三病区</span>
        </div>
        <div class="kpi-value mono">{{ admittedCount }}<span class="kpi-unit">人</span></div>
        <div class="kpi-label">在院在管患者</div>
        <div class="kpi-sub">
          待接收 {{ submittedCount }} 人 · 候床 {{ waitBedCount }} 人
        </div>
      </div>

      <div class="kpi-card kpi-green" @click="router.push('/inpatient/beds')">
        <div class="kpi-top">
          <div class="kpi-icon icon-green">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
              <path d="M2 4v16" />
              <path d="M2 8h18a2 2 0 0 1 2 2v10" />
              <path d="M2 17h20" />
              <path d="M6 8v9" />
            </svg>
          </div>
          <span class="badge badge-success">空床 {{ bedCounts.AVAILABLE }} 张</span>
        </div>
        <div class="kpi-value mono">{{ occupancyRate }}<span class="kpi-unit">%</span></div>
        <div class="kpi-label">病区床位占用率</div>
        <div class="mini-bar">
          <div class="mini-bar-fill fill-green" :style="{ width: `${occupancyRate}%` }"></div>
        </div>
      </div>

      <div class="kpi-card kpi-amber" @click="router.push(`/inpatient/patients/${ctx.admissionNo}/emr`)">
        <div class="kpi-top">
          <div class="kpi-icon icon-amber">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
              <path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z" />
              <polyline points="14 2 14 8 20 8" />
              <line x1="16" y1="13" x2="8" y2="13" />
              <line x1="16" y1="17" x2="8" y2="17" />
            </svg>
          </div>
          <span v-if="blockedDocCount > 0" class="badge badge-danger">阻断 {{ blockedDocCount }}</span>
          <span v-else class="badge badge-warning">待审签</span>
        </div>
        <div class="kpi-value mono">{{ draftDocCount }}<span class="kpi-unit">份</span></div>
        <div class="kpi-label">待签核 AI 病历</div>
        <div class="kpi-sub">
          已签/归档 {{ signedDocCount }} 份 · 共 {{ emrDocs.length }} 份
        </div>
      </div>

      <div class="kpi-card kpi-rose" @click="router.push('/inpatient/nursing/tasks')">
        <div class="kpi-top">
          <div class="kpi-icon icon-rose">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
              <path d="M9 11l3 3L22 4" />
              <path d="M21 12v7a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h11" />
            </svg>
          </div>
          <span v-if="unackedCriticalCount > 0" class="badge badge-danger">危急值 {{ unackedCriticalCount }}</span>
          <span v-else class="badge badge-info">实时联动</span>
        </div>
        <div class="kpi-value mono">{{ nursingQueue.pendingCount }}<span class="kpi-unit">条</span></div>
        <div class="kpi-label">待执行护理任务</div>
        <div class="kpi-sub">
          高危双核 {{ highRiskTaskCount }} 条 · 进行中 {{ inProgressTaskCount }} 条
        </div>
      </div>
    </div>

    <!-- 可视化图表双栏 -->
    <div class="viz-grid">
      <!-- 左图：病区床位状态环形分布图 -->
      <div class="section-card viz-card">
        <div class="section-title">
          <span>病区床位状态分布（联动 CAD 平面图）</span>
          <el-button size="small" text type="primary" @click="router.push('/inpatient/beds')">
            打开平面图 →
          </el-button>
        </div>
        <div class="section-body donut-layout">
          <div class="donut-box">
            <svg viewBox="0 0 160 160" class="donut-svg">
              <circle cx="80" cy="80" r="56" fill="none" stroke="var(--bg)" stroke-width="20" />
              <circle
                v-for="seg in donutSegments"
                :key="seg.key"
                cx="80"
                cy="80"
                r="56"
                fill="none"
                :stroke="seg.color"
                stroke-width="20"
                stroke-linecap="butt"
                :stroke-dasharray="`${seg.length} ${CIRCUMFERENCE}`"
                :stroke-dashoffset="-seg.offset"
                transform="rotate(-90 80 80)"
                class="donut-seg"
              />
            </svg>
            <div class="donut-center">
              <strong class="mono">{{ beds.length }}</strong>
              <span>总床位</span>
            </div>
          </div>

          <div class="donut-legend">
            <button
              v-for="seg in donutSegments"
              :key="seg.key"
              type="button"
              class="legend-row"
              @click="router.push('/inpatient/beds')"
            >
              <span class="legend-dot" :style="{ background: seg.color }"></span>
              <span class="legend-label">{{ seg.label }}</span>
              <strong class="legend-val mono">{{ seg.count }}</strong>
              <span class="legend-pct mono">{{ seg.pct }}%</span>
            </button>
          </div>
        </div>
      </div>

      <!-- 右图：住院业务实时负荷与风险分布条形图 -->
      <div class="section-card viz-card">
        <div class="section-title">
          <span>今日诊疗闭环负荷与病情分布</span>
          <span class="mono" style="font-size: 11px; color: var(--muted)">点击条形直达模块</span>
        </div>
        <div class="section-body bars-layout">
          <button
            v-for="bar in workflowBars"
            :key="bar.key"
            type="button"
            class="bar-row"
            @click="router.push(bar.route)"
          >
            <div class="bar-head">
              <span class="bar-label">{{ bar.label }}</span>
              <strong class="mono bar-val">{{ bar.value }} {{ bar.unit }}</strong>
            </div>
            <div class="bar-track">
              <div
                class="bar-fill"
                :style="{ width: `${bar.pct}%`, background: bar.color }"
              ></div>
            </div>
          </button>

          <div class="severity-strip">
            <span class="sev-title">患者病情分级</span>
            <div class="sev-pills">
              <span class="sev-pill sev-crit">病危 <strong>{{ severityCounts.crit }}</strong></span>
              <span class="sev-pill sev-heavy">病重 <strong>{{ severityCounts.heavy }}</strong></span>
              <span class="sev-pill sev-stable">稳定 <strong>{{ severityCounts.stable }}</strong></span>
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- 在管患者卡片矩阵 -->
    <div class="section-card">
      <div class="section-title">
        <span>在管患者概览与快捷闭环</span>
        <el-button type="primary" size="small" @click="router.push('/inpatient/admissions')">
          查看全部申请（{{ admissions.length }}）
        </el-button>
      </div>
      <div class="section-body">
        <div class="patient-grid">
          <div
            v-for="row in admissions"
            :key="row.id"
            class="p-card"
            :class="`sev-border-${row.severity}`"
          >
            <div class="p-head">
              <div class="p-identity">
                <div class="p-avatar" :class="`av-${row.severity}`">
                  {{ row.patientName.slice(0, 1) }}
                </div>
                <div>
                  <div class="p-name-row">
                    <strong>{{ row.patientName }}</strong>
                    <span class="p-meta">{{ row.gender }} · {{ row.age }}岁</span>
                  </div>
                  <div class="p-sub mono">
                    {{ row.admissionNo || '待生成住院号' }}
                    <span v-if="row.bedCode"> · {{ row.bedCode }}床</span>
                  </div>
                </div>
              </div>
              <span class="badge" :class="statusClass(row.status)">{{ statusLabel(row.status) }}</span>
            </div>

            <div class="p-diag">{{ row.diagnosis }}</div>

            <div class="p-tags">
              <span class="badge badge-neutral">{{ row.nursingLevel }}</span>
              <span class="badge" :class="row.severity === 'CRITICAL' ? 'badge-danger' : row.severity === 'SERIOUS' ? 'badge-warning' : 'badge-neutral'">
                {{ SEVERITY_LABEL[row.severity] }}
              </span>
              <span v-if="row.isolationLevel !== '无'" class="badge badge-info">{{ row.isolationLevel }}</span>
              <span v-if="row.greenChannel" class="badge badge-danger">急诊绿通</span>
              <span v-if="row.allergies.length" class="badge badge-danger">过敏：{{ row.allergies[0] }}</span>
            </div>

            <div class="p-actions">
              <template v-if="row.admissionNo">
                <el-button size="small" type="primary" plain @click="openPatient(row, `/inpatient/patients/${row.admissionNo}/emr`)">
                  病历
                </el-button>
                <el-button size="small" plain @click="openPatient(row, `/inpatient/patients/${row.admissionNo}/orders`)">
                  AI 医嘱
                </el-button>
                <el-button size="small" plain @click="openPatient(row, `/inpatient/patients/${row.admissionNo}/discharge`)">
                  出院
                </el-button>
                <el-button
                  v-if="row.bedCode"
                  size="small"
                  text
                  type="primary"
                  @click="router.push({ path: '/inpatient/beds', query: { bedCode: row.bedCode } })"
                >
                  定位床位
                </el-button>
              </template>
              <el-button v-else size="small" type="primary" @click="router.push('/inpatient/admissions')">
                前往接收生成住院号
              </el-button>
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- 底部：住院业务全流程闭环导航图 -->
    <div class="section-card">
      <div class="section-title">
        <span>住院核心业务闭环导航（点击节点直达）</span>
      </div>
      <div class="section-body">
        <div class="flow-map">
          <template v-for="(step, idx) in flowSteps" :key="step.key">
            <button type="button" class="flow-node" @click="router.push(step.route)">
              <div class="node-num">{{ idx + 1 }}</div>
              <div class="node-body">
                <strong>{{ step.title }}</strong>
                <span>{{ step.desc }}</span>
              </div>
              <span v-if="step.badge" class="badge" :class="step.badgeClass">{{ step.badge }}</span>
            </button>
            <div v-if="idx < flowSteps.length - 1" class="flow-arrow">›</div>
          </template>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { useInpatientApi } from '@/composables/useInpatient'
import { useInpatientContextStore } from '@/stores/inpatientContext'
import { useNursingQueueStore } from '@/stores/nursingQueue'
import { SEVERITY_LABEL, type AdmissionRecord, type AdmissionStatus, type BedInfo, type CriticalValueAlert, type EmrDocument, type NursingTask } from '@/types'

const api = useInpatientApi()
const router = useRouter()
const ctx = useInpatientContextStore()
const nursingQueue = useNursingQueueStore()

const admissions = ref<AdmissionRecord[]>([])
const beds = ref<BedInfo[]>([])
const emrDocs = ref<EmrDocument[]>([])
const tasks = ref<NursingTask[]>([])
const criticalValues = ref<CriticalValueAlert[]>([])

const CIRCUMFERENCE = 2 * Math.PI * 56

const admittedCount = computed(() => admissions.value.filter((a) => a.status === 'ADMITTED').length)
const submittedCount = computed(() => admissions.value.filter((a) => a.status === 'SUBMITTED').length)
const waitBedCount = computed(() => admissions.value.filter((a) => a.status === 'WAIT_BED' || a.status === 'ACCEPTED').length)

const bedCounts = computed(() => {
  const counts = { OCCUPIED: 0, AVAILABLE: 0, RESERVED: 0, CLEANING: 0 }
  for (const b of beds.value) {
    if (b.status === 'OCCUPIED') counts.OCCUPIED++
    else if (b.status === 'AVAILABLE') counts.AVAILABLE++
    else if (b.status === 'RESERVED') counts.RESERVED++
    else counts.CLEANING++
  }
  return counts
})

const occupancyRate = computed(() => {
  if (!beds.value.length) return 0
  return Math.round((bedCounts.value.OCCUPIED / beds.value.length) * 100)
})

const draftDocCount = computed(() => emrDocs.value.filter((d) => d.status === 'DRAFT').length)
const signedDocCount = computed(() => emrDocs.value.filter((d) => d.status === 'SIGNED' || d.status === 'ARCHIVED').length)
const blockedDocCount = computed(() => emrDocs.value.filter((d) => d.evidence.gate === 'BLOCKED').length)
const unackedCriticalCount = computed(() => criticalValues.value.filter((c) => c.status === 'UNACKED').length)
const highRiskTaskCount = computed(() =>
  tasks.value.filter((t) => (t.status === 'PENDING' || t.status === 'IN_PROGRESS') && (t.highRisk || t.title.includes('高危') || t.title.includes('氯化钾'))).length,
)
const inProgressTaskCount = computed(() => tasks.value.filter((t) => t.status === 'IN_PROGRESS').length)

const severityCounts = computed(() => ({
  crit: admissions.value.filter((a) => a.severity === 'CRITICAL').length,
  heavy: admissions.value.filter((a) => a.severity === 'SERIOUS').length,
  stable: admissions.value.filter((a) => a.severity === 'STABLE').length,
}))

const donutSegments = computed(() => {
  const total = beds.value.length || 1
  const defs = [
    { key: 'OCCUPIED', label: '在院占用', count: bedCounts.value.OCCUPIED, color: '#0f766e' },
    { key: 'AVAILABLE', label: '空闲可用', count: bedCounts.value.AVAILABLE, color: '#22c55e' },
    { key: 'RESERVED', label: '预留待入', count: bedCounts.value.RESERVED, color: '#3b82f6' },
    { key: 'CLEANING', label: '消毒 / 维护', count: bedCounts.value.CLEANING, color: '#f59e0b' },
  ]
  let offset = 0
  return defs.map((d) => {
    const ratio = d.count / total
    const length = ratio * CIRCUMFERENCE
    const seg = { ...d, length, offset, pct: Math.round(ratio * 100) }
    offset += length
    return seg
  })
})

const workflowBars = computed(() => {
  const maxVal = Math.max(admissions.value.length, emrDocs.value.length, tasks.value.length, 4)
  return [
    { key: 'adm', label: '住院申请与待分床', value: submittedCount.value + waitBedCount.value, unit: '人', pct: Math.max(8, Math.round(((submittedCount.value + waitBedCount.value) / maxVal) * 100)), color: '#0ea5e9', route: '/inpatient/admissions' },
    { key: 'emr', label: '待签核 / 阻断 AI 病历', value: draftDocCount.value, unit: '份', pct: Math.max(8, Math.round((draftDocCount.value / maxVal) * 100)), color: blockedDocCount.value ? '#ef4444' : '#f59e0b', route: `/inpatient/patients/${ctx.admissionNo}/emr` },
    { key: 'nur', label: '护理待执行任务', value: nursingQueue.pendingCount, unit: '条', pct: Math.max(8, Math.round((nursingQueue.pendingCount / maxVal) * 100)), color: '#0f766e', route: '/inpatient/nursing/tasks' },
    { key: 'cv', label: '未闭环危急值预警', value: unackedCriticalCount.value, unit: '条', pct: unackedCriticalCount.value ? Math.max(18, Math.round((unackedCriticalCount.value / maxVal) * 100)) : 4, color: unackedCriticalCount.value ? '#dc2626' : '#22c55e', route: `/inpatient/patients/${ctx.admissionNo}/orders` },
  ]
})

const flowSteps = computed(() => [
  { key: 'adm', title: '申请接收', desc: '幂等号与急诊绿通', route: '/inpatient/admissions', badge: submittedCount.value ? `${submittedCount.value} 待办` : '', badgeClass: 'badge-warning' },
  { key: 'bed', title: 'CAD 分床', desc: '责任分区与隔离锁', route: '/inpatient/beds', badge: `${bedCounts.value.AVAILABLE} 空床`, badgeClass: 'badge-success' },
  { key: 'ord', title: 'AI 医嘱预审', desc: '危急/过敏拦截建议', route: `/inpatient/patients/${ctx.admissionNo}/orders`, badge: unackedCriticalCount.value ? `${unackedCriticalCount.value} 预警` : '', badgeClass: 'badge-danger' },
  { key: 'nur', title: '护理派单', desc: 'AI 负荷分析与双核', route: '/inpatient/nursing/tasks', badge: `${nursingQueue.pendingCount} 待执行`, badgeClass: 'badge-info' },
  { key: 'emr', title: '病历质控留痕', desc: '证据门控与审签导出', route: `/inpatient/patients/${ctx.admissionNo}/emr`, badge: `${draftDocCount.value} 草稿`, badgeClass: 'badge-warning' },
  { key: 'dis', title: '出院与结算', desc: '选病房/患者闭环释放', route: `/inpatient/patients/${ctx.admissionNo}/discharge`, badge: '', badgeClass: 'badge-neutral' },
])

function statusLabel(s: AdmissionStatus) {
  return {
    DRAFT: '草稿',
    SUBMITTED: '待接收',
    ACCEPTED: '已接收',
    WAIT_BED: '候床中',
    ADMITTED: '在院',
    DISCHARGED: '已出院',
    CANCELLED: '已取消',
  }[s]
}

function statusClass(s: AdmissionStatus) {
  if (s === 'ADMITTED') return 'badge-success'
  if (s === 'SUBMITTED' || s === 'WAIT_BED') return 'badge-warning'
  if (s === 'ACCEPTED') return 'badge-info'
  return 'badge-neutral'
}

function openPatient(row: AdmissionRecord, target: string) {
  if (row.admissionNo) {
    ctx.setPatient({
      admissionNo: row.admissionNo,
      patientName: row.patientName,
      wardName: row.wardName,
      bedCode: row.bedCode,
      diagnosis: row.diagnosis,
      allergies: row.allergies,
    })
  }
  router.push(target)
}

onMounted(async () => {
  const [admList, bedList, docList, taskList, cvList] = await Promise.all([
    api.getAdmissions(),
    api.getBeds(),
    api.getEmrDocs(),
    api.getNursingTasks(),
    api.getCriticalValues(),
  ])
  admissions.value = admList
  emrDocs.value = docList
  tasks.value = taskList
  criticalValues.value = cvList
  nursingQueue.setPendingCount(taskList.filter((t) => t.status === 'PENDING').length)

  // 合并 CAD 平面图缓存床位，确保占用率与床位看板一致
  const mergedBeds: BedInfo[] = []
  const seenIds = new Set<string>()
  for (const key of ['cloudbrain:floorplan:v1:3F', 'cloudbrain:floorplan:v1:4F']) {
    try {
      const raw = localStorage.getItem(key)
      if (!raw) continue
      const parsed = JSON.parse(raw)
      if (Array.isArray(parsed?.beds)) {
        for (const b of parsed.beds as BedInfo[]) {
          if (!seenIds.has(b.id)) {
            seenIds.add(b.id)
            mergedBeds.push(b)
          }
        }
      }
    } catch {
      // 忽略异常
    }
  }
  beds.value = mergedBeds.length ? mergedBeds : bedList
})
</script>

<style scoped>
.workbench-page {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.kpi-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 12px;
}
.kpi-card {
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 12px;
  padding: 14px 16px;
  cursor: pointer;
  transition: transform 0.14s ease, box-shadow 0.14s ease, border-color 0.14s ease;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.kpi-card:hover {
  transform: translateY(-2px);
  box-shadow: var(--shadow-sm);
  border-color: color-mix(in oklch, var(--accent) 45%, var(--border));
}
.kpi-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 4px;
}
.kpi-icon {
  width: 36px;
  height: 36px;
  border-radius: 10px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}
.kpi-icon svg { width: 19px; height: 19px; }
.icon-teal { background: var(--accent-soft); color: var(--accent-text); }
.icon-green { background: var(--success-soft); color: var(--success); }
.icon-amber { background: var(--warning-soft); color: var(--warning); }
.icon-rose { background: var(--danger-soft); color: var(--danger); }
.kpi-value {
  font-size: 30px;
  font-weight: 800;
  color: var(--fg);
  line-height: 1.1;
}
.kpi-unit {
  font-size: 13px;
  font-weight: 500;
  color: var(--muted);
  margin-left: 4px;
}
.kpi-label { font-size: 13px; font-weight: 600; color: var(--fg); }
.kpi-sub { font-size: 11.5px; color: var(--muted); margin-top: 2px; }
.mini-bar {
  height: 6px;
  border-radius: 999px;
  background: var(--bg);
  overflow: hidden;
  margin-top: 6px;
}
.mini-bar-fill { height: 100%; border-radius: 999px; transition: width 0.3s ease; }
.fill-green { background: var(--success); }

.viz-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(340px, 1fr));
  gap: 14px;
}
.viz-card { margin-bottom: 0; }

.donut-layout {
  display: flex;
  align-items: center;
  gap: 24px;
  flex-wrap: wrap;
}
.donut-box {
  position: relative;
  width: 156px;
  height: 156px;
  flex-shrink: 0;
}
.donut-svg { width: 100%; height: 100%; }
.donut-seg { transition: stroke-dasharray 0.35s ease; }
.donut-center {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  pointer-events: none;
}
.donut-center strong { font-size: 26px; color: var(--fg); line-height: 1; }
.donut-center span { font-size: 11.5px; color: var(--muted); margin-top: 4px; }

.donut-legend {
  flex: 1;
  min-width: 180px;
  display: grid;
  gap: 8px;
}
.legend-row {
  display: grid;
  grid-template-columns: 12px 1fr auto 42px;
  align-items: center;
  gap: 8px;
  padding: 6px 10px;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: var(--bg);
  cursor: pointer;
  text-align: left;
  font-size: 12.5px;
  color: var(--fg);
}
.legend-row:hover { border-color: var(--accent); }
.legend-dot { width: 10px; height: 10px; border-radius: 3px; }
.legend-val { font-size: 13px; }
.legend-pct { font-size: 11.5px; color: var(--muted); text-align: right; }

.bars-layout {
  display: flex;
  flex-direction: column;
  gap: 11px;
}
.bar-row {
  border: none;
  background: transparent;
  padding: 0;
  cursor: pointer;
  text-align: left;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.bar-head {
  display: flex;
  justify-content: space-between;
  font-size: 12.5px;
  color: var(--fg);
}
.bar-row:hover .bar-label { color: var(--accent); }
.bar-val { font-size: 12px; color: var(--muted); }
.bar-track {
  height: 9px;
  border-radius: 999px;
  background: var(--bg);
  overflow: hidden;
}
.bar-fill {
  height: 100%;
  border-radius: 999px;
  transition: width 0.35s ease;
}
.severity-strip {
  margin-top: 4px;
  padding-top: 10px;
  border-top: 1px dashed var(--border);
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.sev-title { font-size: 12px; color: var(--muted); }
.sev-pills { display: flex; gap: 8px; flex-wrap: wrap; }
.sev-pill {
  font-size: 11.5px;
  padding: 3px 9px;
  border-radius: 999px;
  background: var(--bg);
  border: 1px solid var(--border);
}
.sev-crit { color: var(--danger); background: var(--danger-soft); border-color: color-mix(in oklch, var(--danger) 30%, var(--border)); }
.sev-heavy { color: var(--warning); background: var(--warning-soft); border-color: color-mix(in oklch, var(--warning) 30%, var(--border)); }
.sev-stable { color: var(--success); background: var(--success-soft); border-color: color-mix(in oklch, var(--success) 30%, var(--border)); }

.patient-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(290px, 1fr));
  gap: 12px;
}
.p-card {
  border: 1px solid var(--border);
  border-left: 3.5px solid var(--accent);
  border-radius: 10px;
  padding: 12px 14px;
  background: var(--surface);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.p-card.sev-border-CRITICAL { border-left-color: var(--danger); }
.p-card.sev-border-SERIOUS { border-left-color: var(--warning); }
.p-card.sev-border-STABLE { border-left-color: var(--success); }
.p-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 8px; }
.p-identity { display: flex; align-items: center; gap: 10px; }
.p-avatar {
  width: 34px;
  height: 34px;
  border-radius: 50%;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-weight: 700;
  font-size: 14px;
  flex-shrink: 0;
  background: var(--accent-soft);
  color: var(--accent-text);
}
.av-CRITICAL { background: var(--danger-soft); color: var(--danger); }
.av-SERIOUS { background: var(--warning-soft); color: var(--warning); }
.p-name-row { display: flex; align-items: baseline; gap: 6px; }
.p-meta { font-size: 11.5px; color: var(--muted); }
.p-sub { font-size: 11px; color: var(--muted); margin-top: 2px; }
.p-diag { font-size: 12.5px; color: var(--fg); line-height: 1.45; }
.p-tags { display: flex; flex-wrap: wrap; gap: 5px; }
.p-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  padding-top: 8px;
  border-top: 1px dashed var(--border);
}

.flow-map {
  display: flex;
  align-items: stretch;
  flex-wrap: wrap;
  gap: 8px;
}
.flow-node {
  flex: 1;
  min-width: 150px;
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--bg);
  padding: 10px 12px;
  display: flex;
  align-items: center;
  gap: 9px;
  cursor: pointer;
  text-align: left;
  transition: all 0.14s ease;
}
.flow-node:hover {
  border-color: var(--accent);
  background: color-mix(in oklch, var(--accent-soft) 35%, var(--surface));
}
.node-num {
  width: 24px;
  height: 24px;
  border-radius: 50%;
  background: var(--accent);
  color: #fff;
  font-size: 12px;
  font-weight: 700;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}
.node-body {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  flex: 1;
}
.node-body strong { font-size: 12.5px; color: var(--fg); }
.node-body span { font-size: 11px; color: var(--muted); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.flow-arrow {
  display: flex;
  align-items: center;
  color: var(--muted);
  font-size: 18px;
  user-select: none;
}
</style>
