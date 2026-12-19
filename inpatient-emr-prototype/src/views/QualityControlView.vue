<template>
  <div class="qc-page">
    <!-- 顶部总览 KPI 与可视化时效条 -->
    <div class="section-card qc-hero-card">
      <div class="qc-hero-top">
        <div>
          <div class="qc-title-row">
            <strong>院感与质控科病历抽检看板</strong>
            <span class="badge badge-accent">按书写时效 · 证据门控 · 隔离合规自动扫描</span>
          </div>
          <div class="qc-sub">
            上次全病区扫描：<span class="mono">{{ lastScanTime }}</span> · 覆盖 {{ docs.length }} 份病历文书、{{ admissions.length }} 位申请/在院患者
          </div>
        </div>
        <el-space size="small">
          <el-button size="small" type="primary" :loading="scanning" @click="runQcScan">
            {{ scanning ? '正在扫描…' : '重新执行质控扫描' }}
          </el-button>
          <el-button size="small" @click="router.push('/inpatient/beds')">打开 CAD 平面图</el-button>
        </el-space>
      </div>

      <div class="qc-kpi-grid">
        <div class="kpi-box">
          <div class="kpi-label">文书准时合规率</div>
          <div class="kpi-value mono">{{ onTimeRate }}%</div>
          <div class="kpi-bar">
            <div class="kpi-bar-fill fill-ok" :style="{ width: `${onTimeRate}%` }"></div>
          </div>
        </div>
        <div class="kpi-box">
          <div class="kpi-label">超时 / 质控退回</div>
          <div class="kpi-value mono val-danger">{{ overdueOrReturnedCount }}</div>
          <div class="kpi-hint">需优先整改闭环</div>
        </div>
        <div class="kpi-box">
          <div class="kpi-label">即将超时预警</div>
          <div class="kpi-value mono val-warn">{{ warningCount }}</div>
          <div class="kpi-hint">剩余时效即将到期</div>
        </div>
        <div class="kpi-box">
          <div class="kpi-label">跨源冲突 / 证据阻断</div>
          <div class="kpi-value mono val-danger">{{ defectConflictCount }}</div>
          <div class="kpi-hint">含 BLOCKED 或未解冲突</div>
        </div>
        <div class="kpi-box">
          <div class="kpi-label">院感隔离登记</div>
          <div class="kpi-value mono val-info">{{ isolationPatients.length }}</div>
          <div class="kpi-hint">隔离患者在院监控中</div>
        </div>
      </div>

      <!-- 病历质量分布可视化横条 -->
      <div class="dist-strip">
        <span class="dist-label">质量分布</span>
        <div class="dist-bar">
          <div
            v-if="passedCount"
            class="seg seg-ok"
            :style="{ flex: passedCount }"
            :title="`合规 ${passedCount} 份`"
          >
            合规 {{ passedCount }}
          </div>
          <div
            v-if="warningOnlyCount"
            class="seg seg-warn"
            :style="{ flex: warningOnlyCount }"
            :title="`预警 ${warningOnlyCount} 份`"
          >
            预警 {{ warningOnlyCount }}
          </div>
          <div
            v-if="defectCount"
            class="seg seg-danger"
            :style="{ flex: defectCount }"
            :title="`缺陷/超时 ${defectCount} 份`"
          >
            缺陷 {{ defectCount }}
          </div>
        </div>
      </div>
    </div>

    <!-- 筛选条 -->
    <div class="section-card">
      <div class="filter-bar">
        <div class="filter-pills">
          <button
            v-for="f in filterOptions"
            :key="f.key"
            type="button"
            class="f-pill"
            :class="{ active: activeFilter === f.key }"
            @click="activeFilter = f.key"
          >
            <span>{{ f.label }}</span>
            <strong class="mono">{{ f.count }}</strong>
          </button>
        </div>
        <el-input
          v-model="keyword"
          size="small"
          clearable
          placeholder="搜索姓名 / 床位 / 住院号 / 文书"
          style="width: 240px"
        />
      </div>

      <!-- 抽检明细表格 -->
      <div class="section-body" style="padding: 0">
        <div class="qc-table-wrap">
          <table class="proto-table">
            <thead>
              <tr>
                <th>患者 / 床位</th>
                <th>病历文书与时效规则</th>
                <th>剩余时效</th>
                <th>证据门控</th>
                <th>检出缺陷 / 院感风险</th>
                <th>当前阶段</th>
                <th>质控处置</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="row in filteredRows"
                :key="row.doc.id"
                :class="{ 'row-defect': row.level === 'DEFECT' }"
              >
                <td>
                  <div class="pat-cell">
                    <span class="pat-avatar" :class="`av-${row.sevClass}`">
                      {{ row.patientName.slice(0, 1) }}
                    </span>
                    <div>
                      <div class="pat-top">
                        <strong>{{ row.patientName }}</strong>
                        <span class="badge badge-info mono">{{ row.bedCode || '待分床' }}</span>
                      </div>
                      <div class="pat-adm mono">{{ row.doc.admissionNo }}</div>
                    </div>
                  </div>
                </td>
                <td>
                  <div style="font-weight: 600">{{ row.doc.title }} <span class="mono" style="color: var(--muted); font-weight: 400">v{{ row.doc.version }}</span></div>
                  <div style="font-size: 11.5px; color: var(--muted)">{{ row.doc.dueRule }}</div>
                </td>
                <td class="mono">
                  <span
                    class="badge"
                    :class="row.doc.dueHoursLeft < 0 ? 'badge-danger' : row.doc.qcStatus === 'WARNING' ? 'badge-warning' : 'badge-success'"
                  >
                    {{ row.doc.dueHoursLeft < 0 ? `已超时 ${Math.abs(row.doc.dueHoursLeft)}h` : `剩余 ${row.doc.dueHoursLeft}h` }}
                  </span>
                </td>
                <td>
                  <span
                    class="badge"
                    :class="row.doc.evidence.gate === 'BLOCKED' ? 'badge-danger' : row.doc.evidence.gate === 'REVIEW_REQUIRED' ? 'badge-warning' : 'badge-success'"
                  >
                    {{ gateLabel(row.doc.evidence.gate) }}
                  </span>
                </td>
                <td>
                  <div v-if="row.defects.length" class="defect-tags">
                    <span
                      v-for="(tag, idx) in row.defects"
                      :key="idx"
                      class="badge"
                      :class="tag.tone === 'danger' ? 'badge-danger' : 'badge-warning'"
                    >
                      {{ tag.text }}
                    </span>
                  </div>
                  <span v-else class="badge badge-success">无明显缺陷</span>
                </td>
                <td>
                  <span class="badge badge-neutral">{{ stageLabel(row.doc.reviewStage) }}</span>
                </td>
                <td>
                  <el-space size="small" wrap>
                    <el-button size="small" type="primary" plain @click="jumpToEditor(row)">
                      整改病历
                    </el-button>
                    <el-button
                      size="small"
                      type="danger"
                      plain
                      :disabled="row.doc.reviewStage === 'RETURNED_QC'"
                      @click="openReturnModal(row.doc)"
                    >
                      退回整改
                    </el-button>
                  </el-space>
                </td>
              </tr>
            </tbody>
          </table>
          <el-empty v-if="!filteredRows.length" description="当前筛选条件下暂无抽检文书" :image-size="56" />
        </div>
      </div>
    </div>

    <!-- 院感隔离监测提示栏 -->
    <div v-if="isolationPatients.length" class="section-card">
      <div class="section-title">
        <span>院感隔离患者专项监测</span>
        <span class="badge badge-warning">共 {{ isolationPatients.length }} 位需隔离管控</span>
      </div>
      <div class="section-body iso-grid">
        <div v-for="p in isolationPatients" :key="p.id" class="iso-card">
          <div class="iso-top">
            <strong>{{ p.patientName }}</strong>
            <span class="badge badge-danger">{{ p.isolationLevel }}</span>
            <span class="badge badge-info mono">{{ p.bedCode || '待分床' }}</span>
          </div>
          <div class="iso-diag">{{ p.diagnosis }}</div>
          <div class="iso-foot">
            <span class="mono">{{ p.admissionNo || '待生成住院号' }}</span>
            <el-button
              v-if="p.bedCode"
              size="small"
              text
              type="primary"
              @click="router.push({ path: '/inpatient/beds', query: { bedCode: p.bedCode } })"
            >
              定位隔离床位
            </el-button>
          </div>
        </div>
      </div>
    </div>

    <!-- 质控退回对话框 -->
    <el-dialog v-model="returnVisible" title="发起质控退回整改" width="460px">
      <template v-if="targetDoc">
        <div style="font-size: 13px; margin-bottom: 10px">
          文书：<strong>{{ targetDoc.title }}</strong>（<span class="mono">{{ targetDoc.admissionNo }}</span>）
        </div>
        <el-form label-width="80px">
          <el-form-item label="退回原因">
            <el-input
              v-model="returnReason"
              type="textarea"
              :rows="3"
              placeholder="请输入具体的质控缺陷或整改要求"
            />
          </el-form-item>
        </el-form>
        <p style="font-size: 12px; color: var(--muted)">
          退回后文书状态将变为「质控退回整改」，若此前已归档则旧归档将自动标记为 <code>SUPERSEDED</code>。
        </p>
      </template>
      <template #footer>
        <el-button @click="returnVisible = false">取消</el-button>
        <el-button type="danger" @click="confirmReturn">确认退回整改</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useInpatientApi } from '@/composables/useInpatient'
import { useInpatientContextStore } from '@/stores/inpatientContext'
import type { AdmissionRecord, EmrDocument, EmrReviewStage, GateStatus } from '@/types'

interface DefectTag {
  text: string
  tone: 'danger' | 'warning'
}

interface QcRow {
  doc: EmrDocument
  patientName: string
  bedCode: string | null
  sevClass: 'stable' | 'serious' | 'critical'
  defects: DefectTag[]
  level: 'OK' | 'WARNING' | 'DEFECT'
}

const router = useRouter()
const api = useInpatientApi()
const ctx = useInpatientContextStore()

const docs = ref<EmrDocument[]>([])
const admissions = ref<AdmissionRecord[]>([])
const activeFilter = ref<'ALL' | 'DEFECT' | 'WARNING' | 'OK'>('ALL')
const keyword = ref('')
const scanning = ref(false)
const lastScanTime = ref(new Date().toLocaleTimeString('zh-CN', { hour12: false }))

const returnVisible = ref(false)
const targetDoc = ref<EmrDocument | null>(null)
const returnReason = ref('请补充关键检验指标复查趋势，并核对跨源生命体征数值一致性。')

const admMap = computed(() => {
  const map = new Map<string, AdmissionRecord>()
  for (const a of admissions.value) {
    if (a.admissionNo) map.set(a.admissionNo, a)
  }
  return map
})

const isolationPatients = computed(() =>
  admissions.value.filter((a) => a.isolationLevel && a.isolationLevel !== '无' && a.status !== 'DISCHARGED'),
)

const qcRows = computed<QcRow[]>(() =>
  docs.value.map((doc) => {
    const adm = admMap.value.get(doc.admissionNo)
    const defects: DefectTag[] = []
    if (doc.dueHoursLeft < 0 || doc.qcStatus === 'OVERDUE') {
      defects.push({ text: '书写超时', tone: 'danger' })
    }
    if (doc.reviewStage === 'RETURNED_QC') {
      defects.push({ text: '质控已退回', tone: 'danger' })
    }
    const unresolved = (doc.conflicts || []).filter((c) => !c.resolved).length
    if (unresolved > 0) {
      defects.push({ text: `跨源冲突 ${unresolved} 处`, tone: 'danger' })
    }
    if (doc.evidence.gate === 'BLOCKED') {
      defects.push({ text: '证据门控阻断', tone: 'danger' })
    } else if (doc.evidence.gate === 'REVIEW_REQUIRED') {
      defects.push({ text: '证据待复核', tone: 'warning' })
    }
    const emptyReq = doc.sections.filter((s) => s.required && !s.content.trim()).length
    if (emptyReq > 0) {
      defects.push({ text: `必填项缺 ${emptyReq} 项`, tone: 'warning' })
    }
    if (adm?.isolationLevel && adm.isolationLevel !== '无') {
      defects.push({ text: `院感·${adm.isolationLevel}`, tone: 'warning' })
    }
    if (doc.qcStatus === 'WARNING' && doc.dueHoursLeft >= 0) {
      defects.push({ text: '时效临期', tone: 'warning' })
    }

    let level: QcRow['level'] = 'OK'
    if (defects.some((d) => d.tone === 'danger')) level = 'DEFECT'
    else if (defects.length > 0) level = 'WARNING'

    const sevClass: QcRow['sevClass'] =
      adm?.severity === 'CRITICAL' ? 'critical' : adm?.severity === 'SERIOUS' ? 'serious' : 'stable'

    return {
      doc,
      patientName: adm?.patientName || '在院患者',
      bedCode: adm?.bedCode || null,
      sevClass,
      defects,
      level,
    }
  }),
)

const passedCount = computed(() => qcRows.value.filter((r) => r.level === 'OK').length)
const warningOnlyCount = computed(() => qcRows.value.filter((r) => r.level === 'WARNING').length)
const defectCount = computed(() => qcRows.value.filter((r) => r.level === 'DEFECT').length)

const overdueOrReturnedCount = computed(() =>
  docs.value.filter((d) => d.dueHoursLeft < 0 || d.qcStatus === 'OVERDUE' || d.reviewStage === 'RETURNED_QC').length,
)
const warningCount = computed(() =>
  docs.value.filter((d) => d.qcStatus === 'WARNING' && d.dueHoursLeft >= 0).length,
)
const defectConflictCount = computed(() =>
  docs.value.filter(
    (d) => d.evidence.gate === 'BLOCKED' || (d.conflicts || []).some((c) => !c.resolved),
  ).length,
)
const onTimeRate = computed(() => {
  if (!docs.value.length) return 100
  const ok = docs.value.filter((d) => d.dueHoursLeft >= 0 && d.qcStatus !== 'OVERDUE').length
  return Math.round((ok / docs.value.length) * 100)
})

const filterOptions = computed(() => [
  { key: 'ALL' as const, label: '全部文书', count: qcRows.value.length },
  { key: 'DEFECT' as const, label: '缺陷 / 超时', count: defectCount.value },
  { key: 'WARNING' as const, label: '临期 / 复核', count: warningOnlyCount.value },
  { key: 'OK' as const, label: '合规通过', count: passedCount.value },
])

const filteredRows = computed(() => {
  const q = keyword.value.trim().toLowerCase()
  return qcRows.value.filter((r) => {
    if (activeFilter.value !== 'ALL' && r.level !== activeFilter.value) return false
    if (!q) return true
    const hay = `${r.patientName} ${r.bedCode || ''} ${r.doc.admissionNo} ${r.doc.title}`.toLowerCase()
    return hay.includes(q)
  })
})

function gateLabel(g: GateStatus) {
  return { READY_FOR_REVIEW: '门控通过', REVIEW_REQUIRED: '需人工复核', BLOCKED: '阻断拦截' }[g]
}

function stageLabel(s: EmrReviewStage) {
  return {
    RESIDENT_DRAFT: '住院医草稿',
    ATTENDING_REVIEW: '待主治审签',
    SIGNED: '已审签',
    ARCHIVED: '已归档',
    RETURNED_QC: '质控退回整改',
  }[s]
}

function jumpToEditor(row: QcRow) {
  const adm = admMap.value.get(row.doc.admissionNo)
  if (adm) {
    ctx.setPatient({
      admissionNo: adm.admissionNo || row.doc.admissionNo,
      patientName: adm.patientName,
      wardName: adm.wardName,
      bedCode: adm.bedCode,
      diagnosis: adm.diagnosis,
      allergies: adm.allergies || [],
    })
  }
  router.push(`/inpatient/patients/${row.doc.admissionNo}/emr`)
}

function openReturnModal(doc: EmrDocument) {
  targetDoc.value = doc
  returnVisible.value = true
}

async function confirmReturn() {
  if (!targetDoc.value || !returnReason.value.trim()) {
    ElMessage.warning('请填写退回原因')
    return
  }
  await api.qcReturnEmrDoc(targetDoc.value.id, returnReason.value.trim())
  returnVisible.value = false
  await load()
  ElMessage.warning(`已退回「${targetDoc.value.title}」整改，旧归档若存在已标 SUPERSEDED`)
}

async function load() {
  const [docList, admList] = await Promise.all([api.getEmrDocs(), api.getAdmissions()])
  docs.value = docList
  admissions.value = admList
}

async function runQcScan() {
  scanning.value = true
  try {
    await load()
    lastScanTime.value = new Date().toLocaleTimeString('zh-CN', { hour12: false })
    ElMessage.success(`质控扫描完成：检出缺陷/超时 ${defectCount.value} 份、预警 ${warningOnlyCount.value} 份`)
  } finally {
    scanning.value = false
  }
}

onMounted(load)
</script>

<style scoped>
.qc-page { display: flex; flex-direction: column; gap: 14px; }
.qc-hero-card { padding: 16px 18px; }
.qc-hero-top {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 14px;
}
.qc-title-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 15px; }
.qc-sub { font-size: 12px; color: var(--muted); margin-top: 4px; }
.qc-kpi-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(155px, 1fr));
  gap: 10px;
}
.kpi-box {
  padding: 10px 12px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--bg);
}
.kpi-label { font-size: 11.5px; color: var(--muted); }
.kpi-value { font-size: 22px; font-weight: 700; margin: 4px 0 3px; color: var(--fg); }
.kpi-value.val-danger { color: var(--danger); }
.kpi-value.val-warn { color: var(--warning); }
.kpi-value.val-info { color: var(--accent); }
.kpi-hint { font-size: 11px; color: var(--muted); }
.kpi-bar { height: 6px; border-radius: 99px; background: var(--border); overflow: hidden; margin-top: 6px; }
.kpi-bar-fill.fill-ok { height: 100%; background: var(--accent); border-radius: 99px; }

.dist-strip {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 12px;
}
.dist-label { font-size: 11.5px; color: var(--muted); white-space: nowrap; font-weight: 600; }
.dist-bar {
  flex: 1;
  display: flex;
  height: 22px;
  border-radius: 6px;
  overflow: hidden;
  border: 1px solid var(--border);
}
.seg {
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 11px;
  font-weight: 600;
  color: #fff;
  white-space: nowrap;
  padding: 0 6px;
}
.seg-ok { background: oklch(56% 0.13 158); }
.seg-warn { background: oklch(66% 0.14 68); }
.seg-danger { background: oklch(57% 0.18 25); }

.filter-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 12px 16px;
  border-bottom: 1px solid var(--border);
}
.filter-pills { display: flex; gap: 6px; flex-wrap: wrap; }
.f-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 5px 11px;
  border-radius: 999px;
  border: 1px solid var(--border);
  background: var(--surface);
  color: var(--fg);
  font-size: 12px;
  cursor: pointer;
  font-family: inherit;
}
.f-pill.active {
  border-color: var(--accent);
  background: color-mix(in oklch, var(--accent) 12%, var(--surface));
  color: var(--accent);
  font-weight: 600;
}
.qc-table-wrap { max-height: 460px; overflow: auto; }
.row-defect { background: color-mix(in oklch, var(--danger) 4%, var(--surface)); }
.pat-cell { display: flex; align-items: center; gap: 8px; }
.pat-avatar {
  width: 28px;
  height: 28px;
  border-radius: 99px;
  color: #fff;
  font-weight: 700;
  font-size: 12px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}
.av-stable { background: oklch(54% 0.13 158); }
.av-serious { background: oklch(62% 0.15 62); }
.av-critical { background: oklch(55% 0.19 25); }
.pat-top { display: flex; align-items: center; gap: 5px; }
.pat-adm { font-size: 10.5px; color: var(--muted); }
.defect-tags { display: flex; flex-wrap: wrap; gap: 4px; }

.iso-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(260px, 1fr)); gap: 10px; }
.iso-card {
  padding: 10px 12px;
  border-radius: 10px;
  border: 1px solid color-mix(in oklch, var(--warning) 40%, var(--border));
  background: color-mix(in oklch, var(--warning) 6%, var(--surface));
}
.iso-top { display: flex; align-items: center; gap: 6px; margin-bottom: 4px; }
.iso-diag { font-size: 12px; color: var(--fg); margin-bottom: 6px; }
.iso-foot { display: flex; justify-content: space-between; align-items: center; font-size: 11px; color: var(--muted); }
</style>
