<template>
  <div class="handover-page">
    <!-- 顶部班次切换与交接进度 -->
    <div class="section-card ho-top-card">
      <div class="ho-top-row">
        <div>
          <div class="ho-title-row">
            <strong>SBAR 三班交接班卡片自动汇总</strong>
            <span class="badge badge-accent">自动提取病程风险 · 危急值 · 待办任务</span>
          </div>
          <div class="ho-sub">
            交接进度：<strong class="mono">{{ confirmedCount }} / {{ sbarCards.length }}</strong> 位在院患者已确认交接
          </div>
        </div>
        <el-space size="small" wrap>
          <el-radio-group v-model="activeShift" size="small">
            <el-radio-button value="白班">白班 08–16</el-radio-button>
            <el-radio-button value="小夜">小夜 16–00</el-radio-button>
            <el-radio-button value="大夜">大夜 00–08</el-radio-button>
          </el-radio-group>
          <el-button size="small" plain @click="confirmAll">一键确认全部</el-button>
        </el-space>
      </div>

      <div class="ho-kpi-strip">
        <div class="ho-kpi">
          <span>在院重点患者</span>
          <strong class="mono">{{ sbarCards.length }}</strong>
        </div>
        <div class="ho-kpi">
          <span>未闭环危急值</span>
          <strong class="mono danger">{{ totalCriticals }}</strong>
        </div>
        <div class="ho-kpi">
          <span>待执行/异常护理任务</span>
          <strong class="mono warn">{{ totalPendingTasks }}</strong>
        </div>
        <div class="ho-kpi">
          <span>病历超时 / 退回 / 冲突</span>
          <strong class="mono danger">{{ totalEmrRisks }}</strong>
        </div>
        <div class="ho-progress">
          <div class="ho-progress-track">
            <div class="ho-progress-fill" :style="{ width: `${progressPercent}%` }"></div>
          </div>
          <span class="mono">{{ progressPercent }}%</span>
        </div>
      </div>

      <div class="ho-filters">
        <button
          v-for="f in filterItems"
          :key="f.key"
          type="button"
          class="ho-pill"
          :class="{ active: activeFilter === f.key }"
          @click="activeFilter = f.key"
        >
          {{ f.label }}
        </button>
      </div>
    </div>

    <!-- SBAR 卡片列表 -->
    <div class="sbar-grid">
      <div
        v-for="card in filteredCards"
        :key="card.patient.admissionNo!"
        class="section-card sbar-card"
        :class="{
          'is-confirmed': confirmedSet.has(confirmKey(card.patient.admissionNo!)),
          'is-critical': card.patient.severity === 'CRITICAL' || card.criticals.length > 0,
        }"
      >
        <div class="sbar-card-head">
          <div class="sbar-pat">
            <span class="sbar-avatar" :class="`av-${sevClass(card.patient.severity)}`">
              {{ card.patient.patientName.slice(0, 1) }}
            </span>
            <div>
              <div class="sbar-pat-row">
                <strong>{{ card.patient.patientName }}</strong>
                <span class="badge badge-info mono">{{ card.patient.bedCode || '待分床' }}</span>
                <span class="badge" :class="sevBadge(card.patient.severity)">{{ SEVERITY_LABEL[card.patient.severity] }}</span>
                <span class="badge badge-neutral">{{ card.patient.nursingLevel }}</span>
              </div>
              <div class="sbar-meta mono">
                {{ card.patient.gender }}/{{ card.patient.age }}岁 · {{ card.patient.admissionNo }} · 管床：{{ card.patient.attendingDoctor }}
              </div>
            </div>
          </div>
          <el-space size="small">
            <el-button
              v-if="card.patient.bedCode"
              size="small"
              text
              type="primary"
              @click="router.push({ path: '/inpatient/beds', query: { bedCode: card.patient.bedCode } })"
            >
              定位床位
            </el-button>
            <el-button size="small" text type="primary" @click="jumpToEmr(card.patient)">打开病历</el-button>
            <el-button
              size="small"
              :type="confirmedSet.has(confirmKey(card.patient.admissionNo!)) ? 'success' : 'primary'"
              :plain="!confirmedSet.has(confirmKey(card.patient.admissionNo!))"
              @click="toggleConfirm(card.patient.admissionNo!)"
            >
              {{ confirmedSet.has(confirmKey(card.patient.admissionNo!)) ? '已交接 ✓' : '确认交接' }}
            </el-button>
          </el-space>
        </div>

        <div class="sbar-body">
          <div class="sbar-row">
            <span class="sbar-letter letter-s">S</span>
            <div class="sbar-content">
              <strong>现状：</strong>
              <span v-if="card.criticals.length" class="badge badge-danger" style="margin-right: 6px">
                危急值 {{ card.criticals[0].itemName }} {{ card.criticals[0].valueText }}
              </span>
              <span>{{ card.situation }}</span>
            </div>
          </div>

          <div class="sbar-row">
            <span class="sbar-letter letter-b">B</span>
            <div class="sbar-content">
              <strong>背景：</strong>主诊断「{{ card.patient.diagnosis }}」；
              过敏：<span :class="{ 'danger-txt': card.patient.allergies.length }">{{ card.patient.allergies.join('、') || '无' }}</span>；
              隔离：{{ card.patient.isolationLevel }}
            </div>
          </div>

          <div class="sbar-row">
            <span class="sbar-letter letter-a">A</span>
            <div class="sbar-content">
              <strong>评估（提取自病程与质控）：</strong>
              <div>{{ card.assessmentExcerpt }}</div>
              <div v-if="card.emrRisks.length" class="risk-tags">
                <span v-for="(r, i) in card.emrRisks" :key="i" class="badge badge-danger">{{ r }}</span>
              </div>
            </div>
          </div>

          <div class="sbar-row">
            <span class="sbar-letter letter-r">R</span>
            <div class="sbar-content">
              <strong>建议与本班关注：</strong>
              <div class="rec-text">{{ card.recommendation }}</div>
              <el-input
                v-model="handoverNotes[confirmKey(card.patient.admissionNo!)]"
                size="small"
                placeholder="补充口头交班嘱托（仅保存在本地演示缓存）"
                style="margin-top: 6px"
              />
            </div>
          </div>
        </div>
      </div>
      <el-empty v-if="!filteredCards.length" description="当前筛选条件下暂无需要交接的在院患者" :image-size="56" />
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useInpatientApi } from '@/composables/useInpatient'
import { useInpatientContextStore } from '@/stores/inpatientContext'
import { SEVERITY_LABEL, type AdmissionRecord, type CriticalValueAlert, type EmrDocument, type NursingTask } from '@/types'

type ShiftName = '白班' | '小夜' | '大夜'

interface SbarCard {
  patient: AdmissionRecord
  criticals: CriticalValueAlert[]
  pendingTasks: NursingTask[]
  emrRisks: string[]
  situation: string
  assessmentExcerpt: string
  recommendation: string
}

const router = useRouter()
const api = useInpatientApi()
const ctx = useInpatientContextStore()

const STORAGE_KEY = 'cloudbrain:handover:sbar:v1'
const activeShift = ref<ShiftName>('白班')
const activeFilter = ref<'ALL' | 'HIGH_RISK' | 'UNCONFIRMED'>('ALL')

const admissions = ref<AdmissionRecord[]>([])
const docs = ref<EmrDocument[]>([])
const criticalValues = ref<CriticalValueAlert[]>([])
const tasks = ref<NursingTask[]>([])

const confirmedSet = ref<Set<string>>(new Set())
const handoverNotes = ref<Record<string, string>>({})

const filterItems = [
  { key: 'ALL' as const, label: '全部在院' },
  { key: 'HIGH_RISK' as const, label: '病危/病重/危急值优先' },
  { key: 'UNCONFIRMED' as const, label: '仅看未确认交接' },
]

function confirmKey(admNo: string) {
  return `${activeShift.value}::${admNo}`
}

function sevClass(s: AdmissionRecord['severity']) {
  if (s === 'CRITICAL') return 'critical'
  if (s === 'SERIOUS') return 'serious'
  return 'stable'
}

function sevBadge(s: AdmissionRecord['severity']) {
  if (s === 'CRITICAL') return 'badge-danger'
  if (s === 'SERIOUS') return 'badge-warning'
  return 'badge-success'
}

const inWardPatients = computed(() =>
  admissions.value.filter((a) => a.admissionNo && (a.status === 'ADMITTED' || a.status === 'WAIT_BED')),
)

const sbarCards = computed<SbarCard[]>(() =>
  inWardPatients.value.map((p) => {
    const admNo = p.admissionNo!
    const pCrits = criticalValues.value.filter((c) => c.admissionNo === admNo && c.status !== 'CLOSED')
    const pTasks = tasks.value.filter(
      (t) =>
        t.admissionNo === admNo &&
        (t.status === 'PENDING' || t.status === 'IN_PROGRESS' || t.status === 'DELAYED' || t.status === 'PARTIAL'),
    )
    const pDocs = docs.value.filter((d) => d.admissionNo === admNo)

    const emrRisks: string[] = []
    for (const d of pDocs) {
      if (d.dueHoursLeft < 0 || d.qcStatus === 'OVERDUE') emrRisks.push(`${d.title}超时`)
      if (d.reviewStage === 'RETURNED_QC') emrRisks.push(`${d.title}质控退回`)
      const unresolved = (d.conflicts || []).filter((c) => !c.resolved).length
      if (unresolved > 0) emrRisks.push(`${d.title}跨源冲突(${unresolved})`)
    }

    const latestDoc = pDocs[0]
    const excerptSec =
      latestDoc?.sections.find((s) => s.key === 'case_features' || s.key === 'present_illness' || s.key === 'chief_complaint') ||
      latestDoc?.sections[0]
    const assessmentExcerpt = excerptSec?.content
      ? `《${latestDoc.title}》${excerptSec.label}：${excerptSec.content.slice(0, 88)}${excerptSec.content.length > 88 ? '…' : ''}`
      : '暂无可摘录病程内容，请接班后重点核对入院评估。'

    const situation = pCrits.length
      ? `存在 ${pCrits.length} 条未闭环危急值，需本班优先追踪处置。`
      : p.status === 'WAIT_BED'
        ? '已建住院号待分床，注意绿色通道资料补录。'
        : `目前在院（${SEVERITY_LABEL[p.severity]}），本班待办护理任务 ${pTasks.length} 项。`

    const recParts: string[] = []
    if (pCrits.length) recParts.push('优先复查电解质/生命体征并完成危急值闭环回写病程')
    if (pTasks.length) recParts.push(`关注待执行任务：${pTasks.slice(0, 2).map((t) => t.title).join('、')}`)
    if (emrRisks.length) recParts.push('及时督办超时或冲突病历整改')
    if (!recParts.length) recParts.push('按常规护理级别巡视并按时完成生命体征记录')

    return {
      patient: p,
      criticals: pCrits,
      pendingTasks: pTasks,
      emrRisks,
      situation,
      assessmentExcerpt,
      recommendation: recParts.join('；') + '。',
    }
  }),
)

const filteredCards = computed(() =>
  sbarCards.value.filter((c) => {
    if (activeFilter.value === 'HIGH_RISK') {
      return c.patient.severity !== 'STABLE' || c.criticals.length > 0 || c.emrRisks.length > 0
    }
    if (activeFilter.value === 'UNCONFIRMED') {
      return !confirmedSet.value.has(confirmKey(c.patient.admissionNo!))
    }
    return true
  }),
)

const totalCriticals = computed(() => sbarCards.value.reduce((acc, c) => acc + c.criticals.length, 0))
const totalPendingTasks = computed(() => sbarCards.value.reduce((acc, c) => acc + c.pendingTasks.length, 0))
const totalEmrRisks = computed(() => sbarCards.value.reduce((acc, c) => acc + c.emrRisks.length, 0))
const confirmedCount = computed(() =>
  sbarCards.value.filter((c) => confirmedSet.value.has(confirmKey(c.patient.admissionNo!))).length,
)
const progressPercent = computed(() =>
  sbarCards.value.length ? Math.round((confirmedCount.value / sbarCards.value.length) * 100) : 100,
)

function persist() {
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(Array.from(confirmedSet.value)))
  } catch {
    // 忽略缓存异常
  }
}

function toggleConfirm(admNo: string) {
  const k = confirmKey(admNo)
  const next = new Set(confirmedSet.value)
  if (next.has(k)) next.delete(k)
  else next.add(k)
  confirmedSet.value = next
  persist()
}

function confirmAll() {
  const next = new Set(confirmedSet.value)
  for (const c of sbarCards.value) next.add(confirmKey(c.patient.admissionNo!))
  confirmedSet.value = next
  persist()
  ElMessage.success(`已完成「${activeShift.value}」全部 ${sbarCards.value.length} 位患者交接确认`)
}

function jumpToEmr(p: AdmissionRecord) {
  if (!p.admissionNo) return
  ctx.setPatient({
    admissionNo: p.admissionNo,
    patientName: p.patientName,
    wardName: p.wardName,
    bedCode: p.bedCode,
    diagnosis: p.diagnosis,
    allergies: p.allergies || [],
  })
  router.push(`/inpatient/patients/${p.admissionNo}/emr`)
}

onMounted(async () => {
  try {
    const raw = localStorage.getItem(STORAGE_KEY)
    if (raw) confirmedSet.value = new Set(JSON.parse(raw))
  } catch {
    // 忽略缓存异常
  }
  const [admList, docList, cvList, taskList] = await Promise.all([
    api.getAdmissions(),
    api.getEmrDocs(),
    api.getCriticalValues(),
    api.getNursingTasks(),
  ])
  admissions.value = admList
  docs.value = docList
  criticalValues.value = cvList
  tasks.value = taskList
})
</script>

<style scoped>
.handover-page { display: flex; flex-direction: column; gap: 14px; }
.ho-top-card { padding: 14px 18px; }
.ho-top-row {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}
.ho-title-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 15px; }
.ho-sub { font-size: 12px; color: var(--muted); margin-top: 4px; }
.ho-kpi-strip {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(145px, 1fr));
  gap: 10px;
  align-items: center;
  margin-bottom: 10px;
}
.ho-kpi {
  padding: 8px 12px;
  border-radius: 9px;
  border: 1px solid var(--border);
  background: var(--bg);
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 12px;
}
.ho-kpi strong { font-size: 18px; }
.ho-kpi strong.danger { color: var(--danger); }
.ho-kpi strong.warn { color: var(--warning); }
.ho-progress { display: flex; align-items: center; gap: 8px; font-size: 12px; font-weight: 700; }
.ho-progress-track { flex: 1; height: 8px; border-radius: 99px; background: var(--border); overflow: hidden; }
.ho-progress-fill { height: 100%; background: var(--accent); border-radius: 99px; transition: width 0.2s ease; }

.ho-filters { display: flex; gap: 6px; flex-wrap: wrap; }
.ho-pill {
  padding: 4px 12px;
  border-radius: 999px;
  border: 1px solid var(--border);
  background: var(--surface);
  color: var(--fg);
  font-size: 12px;
  cursor: pointer;
  font-family: inherit;
}
.ho-pill.active {
  border-color: var(--accent);
  background: color-mix(in oklch, var(--accent) 12%, var(--surface));
  color: var(--accent);
  font-weight: 600;
}

.sbar-grid { display: flex; flex-direction: column; gap: 12px; }
.sbar-card { padding: 14px 16px; transition: border-color 0.16s ease; }
.sbar-card.is-critical { border-left: 4px solid var(--danger); }
.sbar-card.is-confirmed { opacity: 0.85; border-left: 4px solid var(--accent); }
.sbar-card-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 10px;
  flex-wrap: wrap;
  padding-bottom: 10px;
  border-bottom: 1px solid var(--border);
  margin-bottom: 10px;
}
.sbar-pat { display: flex; align-items: center; gap: 10px; }
.sbar-avatar {
  width: 32px;
  height: 32px;
  border-radius: 99px;
  color: #fff;
  font-weight: 700;
  font-size: 14px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}
.av-stable { background: oklch(54% 0.13 158); }
.av-serious { background: oklch(62% 0.15 62); }
.av-critical { background: oklch(55% 0.19 25); }
.sbar-pat-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; font-size: 14px; }
.sbar-meta { font-size: 11px; color: var(--muted); margin-top: 2px; }
.sbar-body { display: grid; gap: 8px; }
.sbar-row { display: flex; align-items: flex-start; gap: 10px; font-size: 12.5px; line-height: 1.5; }
.sbar-letter {
  width: 22px;
  height: 22px;
  border-radius: 6px;
  color: #fff;
  font-weight: 800;
  font-size: 12px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  margin-top: 1px;
}
.letter-s { background: oklch(55% 0.18 25); }
.letter-b { background: oklch(55% 0.12 245); }
.letter-a { background: oklch(62% 0.14 65); }
.letter-r { background: oklch(54% 0.13 158); }
.sbar-content { flex: 1; min-width: 0; }
.danger-txt { color: var(--danger); font-weight: 600; }
.risk-tags { display: flex; flex-wrap: wrap; gap: 5px; margin-top: 5px; }
.rec-text { color: var(--fg); }
</style>
