<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { useRouter } from 'vue-router'
import AppShell from '@/components/AppShell.vue'
import { fmtDateTime, labelOf } from '@/utils/labels'
import {
  filterQcRows,
  qcDefects,
  qcDueLabel,
  qcDueState,
  qcGateLabel,
  qcGateStatus,
  qcGatingSummary,
  qcKpis,
  qcLevelLabel,
  qcLevelOf,
  qcMatchLabel,
  qcReturnBlockedReason,
  useQualityControl,
  type QcLevel,
  type QcRow,
} from '@/composables/useQualityControl'
import { safeMessage } from '@/composables/clinicalAsync'
import { useRolePermissions } from '@/composables/useRolePermissions'

const router = useRouter()
const qc = useQualityControl()
const { canQcReturnEmr } = useRolePermissions()
const filter = reactive({ status: '', keyword: '', onlyConflicts: false })
const levelFilter = ref<QcLevel | ''>('')
const nowMs = computed(() => {
  void qc.rows.value.length
  return Date.now()
})
const visible = computed(() => filterQcRows(qc.rows.value, {
  ...filter,
  level: levelFilter.value,
  now: nowMs.value,
}))
const kpis = computed(() => qcKpis(qc.rows.value))
const matchLabel = computed(() => qcMatchLabel(visible.value.length))
const gateSummary = computed(() => qcGatingSummary(qc.rows.value, nowMs.value))
const levelPills = computed<Array<{ value: QcLevel | ''; label: string; count: number }>>(() => [
  { value: '', label: '全部文书', count: gateSummary.value.total },
  { value: 'DEFECT', label: '缺陷/超时', count: gateSummary.value.defect },
  { value: 'WARNING', label: '临期/复核', count: gateSummary.value.warningOnly },
  { value: 'OK', label: '合规通过', count: gateSummary.value.ok },
])
const distribution = computed(() => {
  const total = gateSummary.value.total > 0 ? gateSummary.value.total : 1
  return [
    {
      key: 'ok',
      label: qcLevelLabel('OK'),
      count: gateSummary.value.ok,
      width: `${Math.round((gateSummary.value.ok / total) * 100)}%`,
    },
    {
      key: 'warning',
      label: qcLevelLabel('WARNING'),
      count: gateSummary.value.warningOnly,
      width: `${Math.round((gateSummary.value.warningOnly / total) * 100)}%`,
    },
    {
      key: 'defect',
      label: qcLevelLabel('DEFECT'),
      count: gateSummary.value.defect,
      width: `${Math.round((gateSummary.value.defect / total) * 100)}%`,
    },
  ]
})
const returnOpen = ref(false)
const reason = ref('')
const active = ref<QcRow | null>(null)

onMounted(async () => {
  await qc.reload()
  window.addEventListener('ai-prefill', consumeAiPrefill)
  consumeAiPrefill()
})

/** AI 助手跳转预填：定位患者病历并打开退回弹窗填入原因，等质控员确认。 */
function consumeAiPrefill() {
  const raw = sessionStorage.getItem('ai-pending-prefill')
  if (!raw) return
  try {
    const action = JSON.parse(raw)
    if (action?.payload?.form !== 'qc-return') return
    sessionStorage.removeItem('ai-pending-prefill')
    const recordId = action.payload.recordId || ''
    const encounterId = action.payload.encounterId || ''
    const row = qc.rows.value.find((r) => (recordId && r.recordId === recordId)
      || (encounterId && r.encounterId === encounterId))
    if (!row) {
      ElMessage.warning('未在质控列表定位到该病历，请手动选择')
      return
    }
    if (row) {
      active.value = row
      reason.value = action.payload.reason || ''
      returnOpen.value = true
    }
  } catch { /* 预填解析失败忽略 */ }
}

function openRecord(row: QcRow) {
  void router.push({
    path: '/emr',
    query: { category: 'INPATIENT', encounterId: row.encounterId, recordId: row.recordId },
  })
}

function askReturn(row: QcRow) {
  active.value = row
  reason.value = ''
  returnOpen.value = true
}

async function submitReturn() {
  const blocked = qcReturnBlockedReason(reason.value)
  if (blocked || !active.value) {
    if (blocked) {
      safeMessage('warning', blocked)
    }
    return
  }
  try {
    const updated = await qc.returnRecord(active.value, reason.value)
    if (updated) {
      returnOpen.value = false
    }
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '质控退回失败')
  }
}

function dueClass(row: QcRow): string {
  if (row.status === 'ARCHIVED' || row.status === 'VOID') return 'is-muted'
  const state = qcDueState(row, nowMs.value)
  return state === 'OVERDUE' ? 'is-danger' : state === 'WARNING' ? 'is-warning' : 'is-success'
}

function gateClass(row: QcRow): string {
  const status = qcGateStatus(row)
  return status === 'BLOCKED' ? 'is-danger' : status === 'REVIEW_REQUIRED' ? 'is-warning' : 'is-success'
}

function statusTagType(status: string): 'success' | 'warning' | 'danger' | 'info' {
  if (status === 'SIGNED' || status === 'ARCHIVED') return 'success'
  if (status === 'RETURNED_QC') return 'danger'
  if (status === 'PENDING_SIGN') return 'warning'
  return 'info'
}

function rowLevel(row: QcRow): QcLevel {
  return qcLevelOf(row, nowMs.value)
}
</script>

<template>
  <AppShell title="质控看板">
    <div class="qc-page">
      <section class="card qc-overview">
        <div class="overview-head">
          <div>
            <span class="eyebrow">质控门控</span>
            <h2>质控门控</h2>
            <p class="overview-sub">按书写时效 · 证据门控 · 跨源冲突统一质控</p>
          </div>
          <div class="rate-block">
            <div class="rate-line">
              <span>准时合规率</span>
              <strong class="calm-mono">{{ gateSummary.onTimeRate }}%</strong>
            </div>
            <div class="progress-track" role="progressbar" :aria-valuenow="gateSummary.onTimeRate" aria-valuemin="0" aria-valuemax="100">
              <span class="progress-fill" :style="{ width: `${gateSummary.onTimeRate}%` }"></span>
            </div>
          </div>
        </div>

        <div class="kpi-grid">
          <div class="kpi-card">
            <span>准时合规率</span>
            <strong class="calm-mono">{{ gateSummary.onTimeRate }}%</strong>
            <small>非超时占比</small>
          </div>
          <div class="kpi-card">
            <span>超时 / 退回</span>
            <strong class="calm-mono danger-text">{{ gateSummary.overdueOrReturned }}</strong>
            <small>超时或质控退回</small>
          </div>
          <div class="kpi-card">
            <span>临期预警</span>
            <strong class="calm-mono warning-text">{{ gateSummary.warning }}</strong>
            <small>6 小时内到期</small>
          </div>
          <div class="kpi-card">
            <span>跨源冲突 / 证据阻断</span>
            <strong class="calm-mono danger-text">{{ gateSummary.conflictOrBlocked }}</strong>
            <small>未解冲突或门控阻断</small>
          </div>
          <div class="kpi-card">
            <span>病历总数</span>
            <strong class="calm-mono">{{ gateSummary.total }}</strong>
            <small>待审签 {{ kpis.pendingSign }} · 已归档 {{ kpis.archived }}</small>
          </div>
        </div>

        <div class="distribution">
          <div class="distribution-head">
            <strong>质量分布</strong>
            <span class="distribution-legend">
              <template v-for="segment in distribution" :key="segment.key">
                <span class="legend-item" :class="`is-${segment.key}`">{{ segment.label }} {{ segment.count }}</span>
              </template>
            </span>
          </div>
          <div class="distribution-bar">
            <span
              v-for="segment in distribution"
              v-show="segment.count > 0"
              :key="segment.key"
              class="distribution-segment"
              :class="`is-${segment.key}`"
              :style="{ width: segment.width }"
            ></span>
          </div>
        </div>
      </section>

      <div class="level-pills" role="tablist" aria-label="按质控分级筛选">
        <button
          v-for="pill in levelPills"
          :key="pill.value || 'ALL'"
          type="button"
          class="level-pill"
          :class="{ active: levelFilter === pill.value }"
          @click="levelFilter = pill.value"
        >
          {{ pill.label }} <span class="calm-mono">{{ pill.count }}</span>
        </button>
      </div>

      <div class="toolbar">
        <el-select v-model="filter.status" clearable placeholder="状态">
          <el-option label="草稿" value="DRAFT" />
          <el-option label="待审签" value="PENDING_SIGN" />
          <el-option label="已签名" value="SIGNED" />
          <el-option label="质控退回" value="RETURNED_QC" />
          <el-option label="已归档" value="ARCHIVED" />
        </el-select>
        <el-input v-model="filter.keyword" placeholder="住院号、患者、病历号或标题" />
        <el-checkbox v-model="filter.onlyConflicts">只看未解冲突</el-checkbox>
        <span class="match-label">{{ matchLabel }}</span>
        <el-button @click="qc.reload()">刷新</el-button>
      </div>

      <el-alert v-if="qc.notice.value" type="success" :title="qc.notice.value" :closable="false" />
      <el-alert v-if="qc.errorMessage.value" type="error" :title="qc.errorMessage.value" :closable="false" />

      <el-table v-loading="qc.loading.value" :data="visible" class="qc-table">
        <el-table-column label="患者" min-width="175">
          <template #default="{ row }">
            <div class="cell-stack">
              <strong>{{ row.patientName || '姓名待同步' }}</strong>
              <span class="cell-sub calm-mono">住院号 {{ row.inpatientNo }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="病历" min-width="220">
          <template #default="{ row }">
            <div class="cell-stack">
              <strong>{{ row.title }}</strong>
              <span class="cell-sub">{{ row.recordNo }} · {{ labelOf(row.recordType) }} · v{{ row.version }}</span>
              <span v-if="row.diagnosis" class="cell-sub">{{ row.diagnosis }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="病历日期 / 截止" min-width="150">
          <template #default="{ row }">
            <div class="cell-stack">
              <span class="calm-mono">{{ row.recordDate || '—' }}</span>
              <span class="cell-sub">截止 {{ row.dueAt ? fmtDateTime(row.dueAt) : '未设时限' }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag size="small" :type="statusTagType(row.status)">{{ labelOf(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="未解冲突" width="96">
          <template #default="{ row }">
            <span class="calm-mono" :class="{ 'danger-text': row.unresolvedConflicts > 0 }">{{ row.unresolvedConflicts }}</span>
          </template>
        </el-table-column>
        <el-table-column label="时效" min-width="150">
          <template #default="{ row }">
            <div class="cell-stack">
              <span class="gate-badge" :class="dueClass(row)">{{ qcDueLabel(row, nowMs) }}</span>
              <span class="cell-sub">{{ row.dueRule || row.dueAt || '未设时限' }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="证据门控" min-width="160">
          <template #default="{ row }">
            <div class="cell-stack">
              <span class="gate-badge" :class="gateClass(row)">{{ qcGateLabel(qcGateStatus(row)) }}</span>
              <span class="cell-sub">{{ qcLevelLabel(rowLevel(row)) }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="缺陷" min-width="190">
          <template #default="{ row }">
            <div v-if="qcDefects(row, nowMs).length" class="defect-tags">
              <span
                v-for="defect in qcDefects(row, nowMs)"
                :key="defect.text"
                class="defect-tag"
                :class="`is-${defect.tone}`"
              >
                {{ defect.text }}
              </span>
            </div>
            <span v-else class="cell-sub">无明显缺陷</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="180" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openRecord(row)">打开</el-button>
            <el-button
              v-if="canQcReturnEmr && (row.status === 'SIGNED' || row.status === 'ARCHIVED')"
              link
              type="danger"
              @click="askReturn(row)"
            >
              质控退回
            </el-button>
          </template>
        </el-table-column>
        <template #empty>
          <div class="empty-state">
            <strong>{{ qc.rows.value.length ? '当前筛选无匹配病历' : '暂无可质控病历' }}</strong>
            <span>{{ qc.rows.value.length ? '可调整状态、分级或关键词重新筛选' : '刷新或等待在院病历生成' }}</span>
          </div>
        </template>
      </el-table>
    </div>

    <el-dialog v-model="returnOpen" title="质控退回">
      <p v-if="active" class="return-target">{{ active.inpatientNo }} · {{ active.title }}</p>
      <el-input v-model="reason" type="textarea" placeholder="退回原因必填" />
      <template #footer>
        <el-button @click="returnOpen = false">取消</el-button>
        <el-button type="primary" @click="submitReturn">确认退回</el-button>
      </template>
    </el-dialog>
  </AppShell>
</template>

<style scoped>
.qc-page { display: grid; gap: 12px; }
.card {
  padding: 16px; border: 1px solid var(--border); border-radius: var(--radius-lg);
  background: var(--surface); box-shadow: var(--shadow-sm);
}
.eyebrow { color: var(--muted); font: 600 10px/1.2 var(--font-mono); letter-spacing: .08em; }
.overview-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; flex-wrap: wrap; }
.overview-head h2 { margin: 4px 0 2px; font-size: 18px; }
.overview-sub { margin: 0; color: var(--muted); font-size: 12px; }
.rate-block { min-width: min(280px, 100%); flex: 1; max-width: 360px; }
.rate-line { display: flex; align-items: baseline; justify-content: space-between; gap: 8px; color: var(--muted); font-size: 12px; }
.rate-line strong { color: var(--accent); font-size: 24px; font-variant-numeric: tabular-nums; }
.progress-track { height: 8px; margin-top: 6px; border-radius: 999px; background: var(--fg-soft); overflow: hidden; }
.progress-fill { display: block; height: 100%; border-radius: inherit; background: linear-gradient(90deg, var(--accent), var(--success)); transition: width var(--duration-base, 220ms) var(--ease-out, ease-out); }
.kpi-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 10px; margin-top: 14px; }
.kpi-card {
  display: grid; gap: 3px; padding: 10px 12px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface-subtle, var(--bg));
  transition:
    border-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    box-shadow var(--duration-fast, 140ms) var(--ease-out, ease-out);
}
.kpi-card:hover {
  border-color: color-mix(in oklch, var(--accent) 40%, var(--border));
  box-shadow: var(--shadow-sm);
}
.kpi-card:focus-within {
  border-color: var(--accent);
  box-shadow: var(--focus-ring);
}
.kpi-card span { color: var(--muted); font-size: 11px; }
.kpi-card strong { font-size: 20px; font-variant-numeric: tabular-nums; }
.kpi-card small { color: var(--muted); font-size: 10px; }
.danger-text { color: var(--danger); }
.warning-text { color: var(--warning); }
.distribution { margin-top: 14px; padding-top: 12px; border-top: 1px solid var(--border); }
.distribution-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; font-size: 12px; }
.distribution-legend { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; color: var(--muted); font-size: 11px; }
.legend-item::before { content: ''; display: inline-block; width: 7px; height: 7px; margin-right: 4px; border-radius: 50%; background: var(--success); }
.legend-item.is-warning::before { background: var(--warning); }
.legend-item.is-defect::before { background: var(--danger); }
.distribution-bar { display: flex; height: 10px; margin-top: 8px; border-radius: 999px; overflow: hidden; background: var(--fg-soft); }
.distribution-segment { height: 100%; transition: width var(--duration-base, 220ms) var(--ease-out, ease-out); }
.distribution-segment.is-ok { background: var(--success); }
.distribution-segment.is-warning { background: var(--warning); }
.distribution-segment.is-defect { background: var(--danger); }
.level-pills { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.level-pill {
  display: inline-flex; align-items: center; gap: 6px; padding: 6px 12px; cursor: pointer;
  border: 1px solid var(--border); border-radius: 999px; background: var(--surface); color: var(--muted); font-size: 12px;
  transition:
    border-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    background-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    box-shadow var(--duration-fast, 140ms) var(--ease-out, ease-out);
}
.level-pill:hover { border-color: var(--accent); color: var(--fg); }
.level-pill:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}
.level-pill.active { border-color: var(--accent); background: var(--accent-soft); color: var(--accent); font-weight: 600; }
.toolbar { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
.match-label { color: var(--muted); font-size: 12px; }
.qc-table { border: 1px solid var(--border); border-radius: var(--radius-lg); overflow: hidden; background: var(--surface); }
.cell-stack { display: grid; gap: 2px; min-width: 0; }
.cell-sub { color: var(--muted); font-size: 11px; line-height: 1.45; word-break: break-word; }
.gate-badge {
  display: inline-flex; align-items: center; width: fit-content; padding: 2px 8px;
  border-radius: 999px; font-size: 11px; font-weight: 600;
}
.gate-badge.is-success { background: var(--success-soft); color: var(--success); }
.gate-badge.is-warning { background: var(--warning-soft); color: var(--warning); }
.gate-badge.is-danger { background: var(--danger-soft); color: var(--danger); }
.gate-badge.is-muted { background: var(--fg-soft); color: var(--muted); }
.defect-tags { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; }
.defect-tag { display: inline-flex; padding: 2px 7px; border-radius: 999px; font-size: 10px; font-weight: 600; }
.defect-tag.is-danger { background: var(--danger-soft); color: var(--danger); }
.defect-tag.is-warning { background: var(--warning-soft); color: var(--warning); }
.empty-state { display: grid; gap: 4px; padding: 18px 0; color: var(--muted); font-size: 12px; text-align: center; }
.return-target { margin: 0 0 10px; color: var(--muted); font-size: 12px; }
.qc-page :deep(.el-button:focus-visible) {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}
@media (max-width: 720px) {
  .card { padding: 14px; }
  .overview-head { flex-direction: column; }
  .rate-block { max-width: none; width: 100%; }
  .kpi-grid { grid-template-columns: repeat(auto-fit, minmax(120px, 1fr)); }
  .qc-table { overflow-x: auto; }
}
@media (prefers-reduced-motion: reduce) {
  .progress-fill,
  .distribution-segment,
  .level-pill,
  .kpi-card {
    transition: none;
  }
}
</style>
