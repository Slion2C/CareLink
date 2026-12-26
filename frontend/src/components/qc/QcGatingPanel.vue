<script setup lang="ts">
import { fmtDateTime, labelOf } from '@/utils/labels'
import { computed, ref } from 'vue'
import {
  filterQcRows,
  qcDefects,
  qcDueLabel,
  qcDueState,
  qcGateLabel,
  qcGateStatus,
  qcGatingSummary,
  qcLevelLabel,
  qcReturnBlockedReason,
  useQualityControl,
  type QcLevel,
  type QcRow,
} from '@/composables/useQualityControl'
import { safeMessage } from '@/composables/clinicalAsync'
import { toUserErrorMessage } from '@/utils/userErrorMessage'

const props = withDefaults(defineProps<{
  bedInfo?: Record<string, { bedLabel: string; wardLabel: string }>
  canReturn?: boolean
  canOpenBoard?: boolean
}>(), {
  canReturn: false,
  canOpenBoard: true,
})

const emit = defineEmits<{
  (e: 'open', row: QcRow): void
  (e: 'open-board'): void
}>()

const qc = useQualityControl()
const levelFilter = ref<QcLevel | ''>('')
const keyword = ref('')
const returnTarget = ref<QcRow | null>(null)
const returnReason = ref('')

const nowMs = computed(() => {
  void qc.rows.value.length
  return Date.now()
})
const summary = computed(() => qcGatingSummary(qc.rows.value, nowMs.value))
const visibleRows = computed(() => filterQcRows(qc.rows.value, {
  status: '',
  keyword: keyword.value,
  onlyConflicts: false,
  level: levelFilter.value,
  now: nowMs.value,
}))
const levelPills = computed<Array<{ value: QcLevel | ''; label: string; count: number }>>(() => [
  { value: '', label: '全部', count: summary.value.total },
  { value: 'DEFECT', label: '缺陷·超时', count: summary.value.defect },
  { value: 'WARNING', label: '临期·复核', count: summary.value.warningOnly },
  { value: 'OK', label: '合规通过', count: summary.value.ok },
])
const distribution = computed(() => {
  const total = summary.value.total > 0 ? summary.value.total : 1
  return [
    {
      key: 'ok',
      label: qcLevelLabel('OK'),
      count: summary.value.ok,
      width: `${Math.round((summary.value.ok / total) * 100)}%`,
    },
    {
      key: 'warning',
      label: qcLevelLabel('WARNING'),
      count: summary.value.warningOnly,
      width: `${Math.round((summary.value.warningOnly / total) * 100)}%`,
    },
    {
      key: 'defect',
      label: qcLevelLabel('DEFECT'),
      count: summary.value.defect,
      width: `${Math.round((summary.value.defect / total) * 100)}%`,
    },
  ]
})

async function refresh() {
  await qc.reload()
}

function clearFilters() {
  levelFilter.value = ''
  keyword.value = ''
}

function openRow(row: QcRow) {
  emit('open', row)
}

function openBoard() {
  emit('open-board')
}

function askReturn(row: QcRow) {
  if (!props.canReturn || (row.status !== 'SIGNED' && row.status !== 'ARCHIVED')) {
    return
  }
  returnTarget.value = row
  returnReason.value = ''
}

function closeReturn() {
  returnTarget.value = null
  returnReason.value = ''
}

async function submitReturn() {
  const target = returnTarget.value
  if (!props.canReturn || !target || (target.status !== 'SIGNED' && target.status !== 'ARCHIVED')) {
    return
  }
  const blocked = qcReturnBlockedReason(returnReason.value)
  if (blocked) {
    safeMessage('warning', blocked)
    return
  }
  try {
    const updated = await qc.returnRecord(target, returnReason.value)
    if (updated) {
      closeReturn()
    }
  } catch (error) {
    safeMessage('error', toUserErrorMessage(error, '质控退回失败'))
  }
}

function dueClass(row: QcRow): string {
  const state = qcDueState(row, nowMs.value)
  return state === 'OVERDUE' ? 'is-danger' : state === 'WARNING' ? 'is-warning' : 'is-success'
}

function gateClass(row: QcRow): string {
  const status = qcGateStatus(row)
  return status === 'BLOCKED' ? 'is-danger' : status === 'REVIEW_REQUIRED' ? 'is-warning' : 'is-success'
}

function bedLabelOf(row: QcRow): string {
  return props.bedInfo?.[row.encounterId]?.bedLabel || '未分床'
}

defineExpose({ refresh })
</script>

<template>
  <section class="card qc-gating-panel">
    <header class="qc-head">
      <div>
        <span class="eyebrow">质控门控</span>
        <h2>质控门控</h2>
        <p class="qc-sub">按书写时效 · 证据门控 · 跨源冲突</p>
      </div>
      <div class="qc-head-actions">
        <el-button size="small" :loading="qc.loading.value" @click="refresh">刷新质控</el-button>
        <el-button v-if="canOpenBoard" size="small" type="primary" plain @click="openBoard">打开质控看板</el-button>
      </div>
    </header>

    <el-alert v-if="qc.notice.value" type="success" :title="qc.notice.value" :closable="false" />
    <el-alert v-if="qc.errorMessage.value" type="error" :title="qc.errorMessage.value" :closable="false" />

    <div class="qc-kpis">
      <div class="qc-kpi qc-kpi-rate">
        <span>准时合规率</span>
        <strong class="calm-mono">{{ summary.onTimeRate }}%</strong>
        <div class="qc-progress" role="progressbar" :aria-valuenow="summary.onTimeRate" aria-valuemin="0" aria-valuemax="100">
          <span :style="{ width: `${summary.onTimeRate}%` }"></span>
        </div>
      </div>
      <div class="qc-kpi">
        <span>超时 / 退回</span>
        <strong class="calm-mono is-danger">{{ summary.overdueOrReturned }}</strong>
      </div>
      <div class="qc-kpi">
        <span>临期预警</span>
        <strong class="calm-mono is-warning">{{ summary.warning }}</strong>
      </div>
      <div class="qc-kpi">
        <span>跨源冲突 / 证据阻断</span>
        <strong class="calm-mono is-danger">{{ summary.conflictOrBlocked }}</strong>
      </div>
      <div class="qc-kpi">
        <span>病历总数</span>
        <strong class="calm-mono">{{ summary.total }}</strong>
      </div>
    </div>

    <div class="qc-distribution">
      <div class="qc-distribution-head">
        <strong>质量分布</strong>
        <span class="qc-distribution-legend">
          <span class="is-ok">{{ qcLevelLabel('OK') }} {{ summary.ok }}</span>
          <span class="is-warning">{{ qcLevelLabel('WARNING') }} {{ summary.warningOnly }}</span>
          <span class="is-defect">{{ qcLevelLabel('DEFECT') }} {{ summary.defect }}</span>
        </span>
      </div>
      <div class="qc-distribution-bar">
        <span
          v-for="segment in distribution"
          v-show="segment.count > 0"
          :key="segment.key"
          class="qc-distribution-segment"
          :class="`is-${segment.key}`"
          :style="{ width: segment.width }"
        ></span>
      </div>
    </div>

    <div class="qc-toolbar">
      <div class="qc-pills" role="tablist" aria-label="质控分级筛选">
        <button
          v-for="pill in levelPills"
          :key="pill.value || 'ALL'"
          type="button"
          class="qc-pill"
          :class="{ active: levelFilter === pill.value }"
          @click="levelFilter = pill.value"
        >
          {{ pill.label }} <span class="calm-mono">{{ pill.count }}</span>
        </button>
      </div>
      <div class="qc-search">
        <el-input
          v-model="keyword"
          size="small"
          clearable
          placeholder="搜索住院号 / 患者 / 病历号 / 标题"
        />
        <span class="qc-match calm-mono">{{ visibleRows.length }} / {{ qc.rows.value.length }} 条</span>
      </div>
    </div>

    <div v-if="qc.loading.value && qc.rows.value.length === 0" class="qc-empty">质控数据加载中…</div>
    <div v-else-if="qc.rows.value.length === 0" class="qc-empty">暂无可质控病历</div>
    <div v-else-if="visibleRows.length === 0" class="qc-empty">
      <span>未找到匹配的质控病历</span>
      <button type="button" class="qc-clear" @click="clearFilters">清空筛选</button>
    </div>
    <div v-else class="qc-table-wrap">
      <table class="qc-table">
        <thead>
          <tr>
            <th>患者 / 住院</th>
            <th>病历文书</th>
            <th>时效</th>
            <th>证据门控</th>
            <th>缺陷</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in visibleRows" :key="row.recordId">
            <td>
              <strong class="calm-mono">{{ row.inpatientNo }}</strong>
              <span class="qc-cell-sub">患者编号 {{ row.patientId }} · {{ bedLabelOf(row) }}</span>
              <span v-if="bedInfo?.[row.encounterId]?.wardLabel" class="qc-cell-sub">
                {{ bedInfo[row.encounterId].wardLabel }}
              </span>
            </td>
            <td>
              <strong>{{ row.title }}</strong>
              <span class="qc-cell-sub">{{ row.recordNo }} · v{{ row.version }}</span>
              <span v-if="row.diagnosis" class="qc-cell-sub">{{ row.diagnosis }}</span>
            </td>
            <td>
              <span class="qc-badge" :class="dueClass(row)">{{ qcDueLabel(row, nowMs) }}</span>
              <span class="qc-cell-sub">{{ row.dueRule || (row.dueAt ? fmtDateTime(row.dueAt) : '未设时限') }}</span>
            </td>
            <td>
              <span class="qc-badge" :class="gateClass(row)">{{ qcGateLabel(qcGateStatus(row)) }}</span>
              <span class="qc-cell-sub">{{ labelOf(row.reviewStage || row.status) }}</span>
            </td>
            <td>
              <div v-if="qcDefects(row, nowMs).length" class="qc-defects">
                <span
                  v-for="defect in qcDefects(row, nowMs)"
                  :key="defect.text"
                  class="qc-defect"
                  :class="`is-${defect.tone}`"
                >
                  {{ defect.text }}
                </span>
              </div>
              <span v-else class="qc-cell-sub">无明显缺陷</span>
            </td>
            <td>
              <div class="qc-row-actions">
                <button type="button" class="qc-action" @click="openRow(row)">打开病历</button>
                <button
                  v-if="canReturn && (row.status === 'SIGNED' || row.status === 'ARCHIVED')"
                  type="button"
                  class="qc-action is-danger"
                  @click="askReturn(row)"
                >
                  质控退回
                </button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <div
      v-if="returnTarget"
      class="qc-modal-backdrop"
      role="dialog"
      aria-modal="true"
      aria-label="质控退回"
    >
      <div class="qc-modal">
        <h3>质控退回</h3>
        <p class="qc-modal-target">{{ returnTarget.inpatientNo }} · {{ returnTarget.title }}</p>
        <textarea
          v-model="returnReason"
          class="qc-modal-reason"
          rows="4"
          placeholder="退回原因必填"
        ></textarea>
        <div class="qc-modal-actions">
          <button type="button" class="qc-action" @click="closeReturn">取消</button>
          <button type="button" class="qc-action is-primary" @click="submitReturn">确认退回</button>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.qc-gating-panel { display: grid; gap: 12px; }
.qc-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
.qc-head h2 { margin: 4px 0 2px; font-size: 16px; }
.qc-sub { margin: 0; color: var(--muted); font-size: 12px; }
.qc-head-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.qc-kpis { display: grid; grid-template-columns: repeat(auto-fit, minmax(140px, 1fr)); gap: 10px; }
.qc-kpi {
  display: grid; gap: 3px; padding: 10px 12px; border: 1px solid var(--border);
  border-radius: 10px; background: var(--bg);
}
.qc-kpi span { color: var(--muted); font-size: 11px; }
.qc-kpi strong { font-size: 19px; }
.qc-kpi-rate { min-width: 180px; }
.qc-progress { height: 7px; margin-top: 4px; border-radius: 999px; background: var(--fg-soft); overflow: hidden; }
.qc-progress span { display: block; height: 100%; border-radius: inherit; background: linear-gradient(90deg, var(--accent), var(--success)); }
.is-danger { color: var(--danger); }
.is-warning { color: var(--warning); }
.is-success { color: var(--success); }
.qc-kpi strong.is-danger { color: var(--danger); }
.qc-kpi strong.is-warning { color: var(--warning); }
.qc-distribution { padding-top: 8px; border-top: 1px solid var(--border); }
.qc-distribution-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; font-size: 12px; }
.qc-distribution-legend { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; font-size: 11px; }
.qc-distribution-legend .is-ok { color: var(--success); }
.qc-distribution-legend .is-warning { color: var(--warning); }
.qc-distribution-legend .is-defect { color: var(--danger); }
.qc-distribution-bar { display: flex; height: 9px; margin-top: 7px; border-radius: 999px; overflow: hidden; background: var(--fg-soft); }
.qc-distribution-segment { height: 100%; }
.qc-distribution-segment.is-ok { background: var(--success); }
.qc-distribution-segment.is-warning { background: var(--warning); }
.qc-distribution-segment.is-defect { background: var(--danger); }
.qc-toolbar { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; }
.qc-pills { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.qc-pill {
  display: inline-flex; align-items: center; gap: 5px; padding: 5px 10px; cursor: pointer;
  border: 1px solid var(--border); border-radius: 999px; background: var(--surface); color: var(--muted); font-size: 11px;
}
.qc-pill:hover { border-color: var(--accent); color: var(--fg); }
.qc-pill.active { border-color: var(--accent); background: var(--accent-soft); color: var(--accent); font-weight: 600; }
.qc-search { display: flex; align-items: center; gap: 8px; flex: 1; min-width: 220px; justify-content: flex-end; }
.qc-search :deep(.el-input) { width: min(280px, 100%); }
.qc-match { color: var(--muted); font-size: 11px; white-space: nowrap; }
.qc-empty { display: flex; align-items: center; justify-content: center; gap: 8px; flex-wrap: wrap; padding: 18px 10px; color: var(--muted); font-size: 12px; border: 1px dashed var(--border); border-radius: 10px; }
.qc-clear { padding: 4px 10px; border: 1px solid var(--accent); border-radius: 999px; background: var(--surface); color: var(--accent); font-size: 11px; cursor: pointer; }
.qc-table-wrap { overflow-x: auto; border: 1px solid var(--border); border-radius: 10px; }
.qc-table { width: 100%; border-collapse: collapse; font-size: 12px; }
.qc-table th { padding: 8px 10px; text-align: left; background: var(--fg-soft); color: var(--muted); font-size: 11px; font-weight: 600; white-space: nowrap; }
.qc-table td { padding: 9px 10px; border-top: 1px solid var(--border); vertical-align: top; }
.qc-table td strong { display: block; color: var(--fg); font-size: 12px; }
.qc-cell-sub { display: block; color: var(--muted); font-size: 11px; line-height: 1.45; word-break: break-word; }
.qc-badge { display: inline-flex; align-items: center; padding: 2px 7px; border-radius: 999px; font-size: 11px; font-weight: 600; white-space: nowrap; }
.qc-badge.is-success { background: var(--success-soft); color: var(--success); }
.qc-badge.is-warning { background: var(--warning-soft); color: var(--warning); }
.qc-badge.is-danger { background: var(--danger-soft); color: var(--danger); }
.qc-defects { display: flex; align-items: center; gap: 4px; flex-wrap: wrap; }
.qc-defect { display: inline-flex; padding: 2px 7px; border-radius: 999px; font-size: 10px; font-weight: 600; }
.qc-defect.is-danger { background: var(--danger-soft); color: var(--danger); }
.qc-defect.is-warning { background: var(--warning-soft); color: var(--warning); }
.qc-row-actions { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.qc-action {
  padding: 4px 9px; border: 1px solid var(--border); border-radius: 7px;
  background: var(--surface); color: var(--fg); font-size: 11px; cursor: pointer;
}
.qc-action:hover { border-color: var(--accent); color: var(--accent); }
.qc-action.is-primary { border-color: var(--accent); background: var(--accent); color: #fff; }
.qc-action.is-danger { color: var(--danger); }
.qc-action.is-danger:hover { border-color: var(--danger); color: var(--danger); }
.qc-modal-backdrop {
  position: fixed; inset: 0; z-index: 30; display: grid; place-items: center;
  padding: 16px; background: rgba(15, 23, 42, 0.32);
}
.qc-modal { width: min(440px, 100%); display: grid; gap: 10px; padding: 16px; border: 1px solid var(--border); border-radius: var(--radius-md); background: var(--surface); box-shadow: var(--shadow-lg); }
.qc-modal h3 { margin: 0; font-size: 15px; }
.qc-modal-target { margin: 0; color: var(--muted); font-size: 12px; }
.qc-modal-reason { width: 100%; padding: 8px 10px; border: 1px solid var(--border); border-radius: 8px; color: var(--fg); font: inherit; font-size: 12px; resize: vertical; }
.qc-modal-actions { display: flex; align-items: center; justify-content: flex-end; gap: 8px; }
@media (max-width: 760px) {
  .qc-search { justify-content: flex-start; width: 100%; flex-wrap: wrap; }
  .qc-table th, .qc-table td { padding: 7px 8px; }
}
</style>
