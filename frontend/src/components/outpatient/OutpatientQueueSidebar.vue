<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { displayName, labelOf } from '@/utils/labels'
import { ElMessage } from 'element-plus'
import type { OutpatientCallStation } from '@/composables/useOutpatientCall'
import type { OutpatientCallView } from '@/api/outpatientCall'
import { useRolePermissions } from '@/composables/useRolePermissions'
import {
  callDisplayPhase,
  callResultMatchesVisitDate,
  formatArrivalClock,
  visibleCurrentCall,
} from './outpatientPanelHelpers'

const props = defineProps<{
  station: OutpatientCallStation
  registrationId: string
  patientId: string
}>()

const emit = defineEmits<{
  (e: 'update:registrationId', value: string): void
  (e: 'update:patientId', value: string): void
  (e: 'confirm-arrival', call: OutpatientCallView): void
  (e: 'complete-visit', call: OutpatientCallView): void
}>()

const { canAccessOutpatientStation } = useRolePermissions()
const keyword = ref('')
const checkInRegistrationId = ref(props.registrationId)
const skipReason = ref('')

const visitDate = computed({
  get: () => props.station.activeVisitDate.value,
  set: (value: string) => {
    props.station.activeVisitDate.value = value
  },
})

const currentCall = computed(() => visibleCurrentCall(
  props.station.queue.value?.currentCall ?? null,
  props.station.lastCall.value,
  props.station.activeVisitDate.value,
))

const currentCallArrived = computed(() => props.station.isCallArrived(currentCall.value))

const currentPhase = computed(() => callDisplayPhase(currentCall.value, currentCallArrived.value))

const currentPhaseLabel = computed(() => {
  const info = currentPhase.value
  if (info.phase === 'CALLING') {
    return `呼叫中（第 ${currentCall.value?.callCount ?? 1} 次）`
  }
  if (info.phase === 'ARRIVED') {
    const time = formatArrivalClock(props.station.arrivalTimeOf(currentCall.value))
    return time ? `已到诊 ${time}` : '已到诊'
  }
  return info.label
})

const waitingRows = computed(() => {
  const queue = props.station.queue.value
  if (!queue || queue.visitDate !== props.station.activeVisitDate.value) {
    return []
  }
  return queue.waiting.filter((row) => row.registrationId !== currentCall.value?.registrationId)
})

const filteredWaiting = computed(() => {
  const text = keyword.value.trim().toLowerCase()
  if (!text) {
    return waitingRows.value
  }
  return waitingRows.value.filter((row) =>
    [row.registrationId, row.patientId, row.patientName ?? '', String(row.queueNo ?? '')]
      .some((value) => value.toLowerCase().includes(text)))
})

const skippedRows = computed(() => {
  const queue = props.station.queue.value
  if (!queue || queue.visitDate !== props.station.activeVisitDate.value) {
    return []
  }
  return queue.skipped ?? []
})

const totalCount = computed(() => waitingRows.value.length + (currentCall.value ? 1 : 0))
const waitingCount = computed(() => waitingRows.value.filter((row) =>
  row.status !== 'SKIPPED' && row.status !== 'CANCELLED').length)
const currentCount = computed(() => (currentCall.value ? 1 : 0))
const checkedInCount = computed(() => {
  const inRows = waitingRows.value.filter((row) => row.status === 'CHECKED_IN').length
  const lastCheckIn = props.station.lastCheckIn.value
  const alreadyCounted = lastCheckIn
    ? waitingRows.value.some((row) => row.registrationId === lastCheckIn.registrationId)
      || currentCall.value?.registrationId === lastCheckIn.registrationId
    : true
  return inRows + (callResultMatchesVisitDate(lastCheckIn, visitDate.value) && !alreadyCounted ? 1 : 0)
})

watch(() => props.registrationId, (value) => {
  if (value) {
    checkInRegistrationId.value = value
  }
})

function statusLabel(status: string | null | undefined): string {
  if (status === 'IN_PROGRESS') return '就诊中'
  if (status === 'CHECKED_IN') return '已签到'
  if (status === 'SKIPPED') return '已过号'
  if (status === 'WAITING') return '候诊中'
  return status ? labelOf(status) : '候诊中'
}

function statusClass(status: string | null | undefined): string {
  if (status === 'IN_PROGRESS' || status === 'CHECKED_IN') return 'treating'
  if (status === 'SKIPPED') return 'wait'
  return 'wait'
}

function syncContext(registrationId: string, patientId: string) {
  emit('update:registrationId', registrationId)
  emit('update:patientId', patientId)
}

function selectRow(row: { registrationId: string; patientId: string }) {
  syncContext(row.registrationId, row.patientId)
}

async function loadQueue() {
  try {
    await props.station.loadQueue(visitDate.value)
  } catch {
    // errorMessage 保留在 composable
  }
}

async function doCheckIn() {
  if (!canAccessOutpatientStation.value) {
    return
  }
  const requestDate = visitDate.value
  try {
    const view = await props.station.checkIn(checkInRegistrationId.value)
    if (callResultMatchesVisitDate(view, visitDate.value)) {
      syncContext(view.registrationId, view.patientId)
      ElMessage.success('门诊签到成功')
    }
    if (visitDate.value === requestDate) {
      await loadQueue()
    }
  } catch {
    // errorMessage 保留在 composable
  }
}

async function doCallNext() {
  if (!canAccessOutpatientStation.value) {
    return
  }
  const requestDate = visitDate.value
  try {
    const call = await props.station.callNext(requestDate)
    if (call && callResultMatchesVisitDate(call, visitDate.value)) {
      syncContext(call.registrationId, call.patientId)
    }
    if (visitDate.value === requestDate) {
      await loadQueue()
    }
  } catch {
    // errorMessage 保留在 composable
  }
}

async function doCallPatient(registrationId: string, patientId?: string) {
  if (!canAccessOutpatientStation.value) {
    return
  }
  const requestDate = visitDate.value
  try {
    const call = await props.station.callPatient(registrationId)
    if (callResultMatchesVisitDate(call, visitDate.value)) {
      syncContext(call.registrationId, call.patientId || patientId || props.patientId)
      if (visitDate.value === requestDate) {
        await loadQueue()
      }
    }
  } catch {
    // errorMessage 保留在 composable
  }
}

async function doSkipPatient(registrationId: string) {
  if (!canAccessOutpatientStation.value || !registrationId.trim()) {
    return
  }
  const requestDate = visitDate.value
  try {
    await props.station.skipPatient(registrationId, skipReason.value)
    if (visitDate.value === requestDate) {
      await loadQueue()
    }
  } catch {
    // errorMessage 保留在 composable
  }
}

async function doRestoreSkipped(row: OutpatientCallView) {
  if (!canAccessOutpatientStation.value || props.station.submitting.value) {
    return
  }
  const requestDate = visitDate.value
  try {
    const view = await props.station.restoreSkipped(row.registrationId)
    syncContext(view.registrationId, view.patientId)
    ElMessage.success(`已恢复候诊，排到队尾（新排队号 #${view.queueNo ?? '—'}），可叫号`)
    if (visitDate.value === requestDate) {
      await loadQueue()
    }
  } catch {
    ElMessage.error(props.station.errorMessage.value || '过号恢复失败')
  }
}

function doConfirmArrival(call: OutpatientCallView | null | undefined) {
  if (!canAccessOutpatientStation.value || !call) {
    return
  }
  syncContext(call.registrationId, call.patientId)
  emit('confirm-arrival', call)
}

function doCompleteVisit(call: OutpatientCallView | null | undefined) {
  if (!canAccessOutpatientStation.value || !call || props.station.submitting.value) {
    return
  }
  emit('complete-visit', call)
}

onMounted(async () => {
  if (!visitDate.value) {
    const now = new Date()
    const year = now.getFullYear()
    const month = String(now.getMonth() + 1).padStart(2, '0')
    const day = String(now.getDate()).padStart(2, '0')
    visitDate.value = `${year}-${month}-${day}`
  }
  await loadQueue()
})
</script>

<template>
  <aside class="queue-panel" aria-label="候诊队列">
    <div class="queue-heading">
      <div>
        <span class="eyebrow">今日候诊</span>
        <h2>候诊队列</h2>
      </div>
      <span class="queue-total" aria-label="候诊总数">{{ totalCount }}</span>
    </div>

    <div class="queue-metrics" aria-label="候诊概览">
      <div>
        <strong>{{ waitingCount }}</strong>
        <span>待接诊</span>
      </div>
      <div>
        <strong class="accent-text">{{ currentCount }}</strong>
        <span>当前叫号</span>
      </div>
      <div>
        <strong class="success-text">{{ checkedInCount }}</strong>
        <span>已签到</span>
      </div>
    </div>

    <el-alert
      v-if="station.errorMessage.value"
      type="error"
      :closable="false"
      show-icon
      :title="station.errorMessage.value"
      class="queue-alert"
    />

    <div class="queue-toolbar">
      <div class="date-row">
        <input
          v-model="visitDate"
          class="queue-date"
          type="date"
          aria-label="就诊日期"
          @change="loadQueue"
        />
        <button
          type="button"
          class="ghost-btn"
          :disabled="station.loading.value"
          @click="loadQueue"
        >
          {{ station.loading.value ? '刷新中…' : '刷新' }}
        </button>
      </div>
      <input
        v-model="keyword"
        class="queue-search"
        type="search"
        placeholder="筛选挂号单 / 患者编号 / 排队号"
        aria-label="筛选候诊队列"
      />
      <div class="queue-action-row">
        <el-button
          type="primary"
          size="small"
          :loading="station.submitting.value"
          :disabled="!canAccessOutpatientStation || station.submitting.value"
          @click="doCallNext"
        >
          叫下一位
        </el-button>
        <el-input
          v-model="skipReason"
          size="small"
          placeholder="过号原因（可选）"
          class="skip-input"
        />
      </div>
      <div class="checkin-row">
        <el-input
          v-model="checkInRegistrationId"
          size="small"
          placeholder="挂号单号"
          aria-label="代签到挂号单号"
        />
        <el-button
          size="small"
          type="success"
          :loading="station.submitting.value"
          :disabled="!canAccessOutpatientStation || station.submitting.value"
          @click="doCheckIn"
        >
          代签到
        </el-button>
      </div>
    </div>

    <div v-if="currentCall" class="pinned-call-wrap">
      <span class="pinned-label">当前叫号</span>
      <button
        type="button"
        class="call-card pinned-call-card"
        :class="{ active: currentCall.registrationId === registrationId }"
        @click="selectRow(currentCall)"
      >
        <span class="live-dot" :class="currentPhase.tone" aria-label="实时叫号"></span>
        <span class="call-card-main">
          <span class="call-card-top">
            <strong>{{ displayName(currentCall.patientName) }}</strong>
            <span class="queue-no">#{{ currentCall.queueNo ?? '—' }}</span>
          </span>
          <span class="call-card-meta">挂号 {{ currentCall.registrationId }} · 患者编号 {{ currentCall.patientId }} · {{ currentPhaseLabel }}</span>
        </span>
      </button>
      <div class="pinned-actions">
        <template v-if="currentPhase.phase === 'CALLING'">
          <el-button
            size="small"
            type="primary"
            :disabled="!canAccessOutpatientStation || station.submitting.value"
            @click="doConfirmArrival(currentCall)"
          >
            确认患者到达
          </el-button>
          <el-button
            size="small"
            :disabled="!canAccessOutpatientStation || station.submitting.value"
            @click="doCallPatient(currentCall.registrationId, currentCall.patientId)"
          >
            重呼
          </el-button>
          <el-button
            size="small"
            type="warning"
            :disabled="!canAccessOutpatientStation || station.submitting.value"
            @click="doSkipPatient(currentCall.registrationId)"
          >
            过号
          </el-button>
        </template>
        <template v-else-if="currentPhase.phase === 'ARRIVED'">
          <el-button
            size="small"
            type="success"
            :loading="station.submitting.value"
            :disabled="!canAccessOutpatientStation || station.submitting.value"
            @click="doCompleteVisit(currentCall)"
          >
            完成接诊
          </el-button>
          <el-button
            size="small"
            type="warning"
            :disabled="!canAccessOutpatientStation || station.submitting.value"
            @click="doSkipPatient(currentCall.registrationId)"
          >
            过号
          </el-button>
        </template>
        <template v-else>
          <el-button
            size="small"
            type="primary"
            :disabled="!canAccessOutpatientStation || station.submitting.value"
            @click="doCallPatient(currentCall.registrationId, currentCall.patientId)"
          >
            重呼
          </el-button>
          <el-button
            size="small"
            type="warning"
            :disabled="!canAccessOutpatientStation || station.submitting.value"
            @click="doSkipPatient(currentCall.registrationId)"
          >
            过号
          </el-button>
        </template>
      </div>
    </div>

    <div class="queue-list" role="listbox" aria-label="候诊患者">
      <div v-if="station.loading.value && !filteredWaiting.length" class="queue-empty">
        正在加载候诊队列…
      </div>
      <div v-else-if="!filteredWaiting.length" class="queue-empty">
        <strong>暂无候诊患者</strong>
        <span>可切换日期、刷新或手动输入接诊上下文</span>
      </div>
      <button
        v-for="row in filteredWaiting"
        :key="row.registrationId"
        type="button"
        class="queue-card"
        :class="{ active: row.registrationId === registrationId }"
        role="option"
        :aria-selected="row.registrationId === registrationId"
        @click="selectRow(row)"
      >
        <span class="queue-avatar" aria-hidden="true">{{ displayName(row.patientName, '患').slice(0, 1) }}</span>
        <span class="queue-card-main">
          <span class="queue-card-top">
            <strong>{{ displayName(row.patientName) }}</strong>
            <span class="queue-no">#{{ row.queueNo ?? '—' }}</span>
          </span>
          <span class="queue-card-meta">挂号 {{ row.registrationId }} · 患者编号 {{ row.patientId }}</span>
          <span class="queue-card-tags">
            <span class="status-tag" :class="statusClass(row.status)">{{ statusLabel(row.status) }}</span>
          </span>
        </span>
        <span class="card-call-action">
          <el-button
            size="small"
            link
            type="primary"
            :disabled="!canAccessOutpatientStation || station.submitting.value"
            @click.stop="doCallPatient(row.registrationId, row.patientId)"
          >
            叫号
          </el-button>
        </span>
      </button>
    </div>

    <div v-if="skippedRows.length" class="skipped-wrap" aria-label="已过号患者">
      <span class="skipped-label">已过号（恢复后排到队尾）</span>
      <div
        v-for="row in skippedRows"
        :key="row.registrationId"
        class="queue-card skipped-card"
        :class="{ active: row.registrationId === registrationId }"
        @click="selectRow(row)"
      >
        <span class="queue-avatar" aria-hidden="true">{{ displayName(row.patientName, '患').slice(0, 1) }}</span>
        <span class="queue-card-main">
          <span class="queue-card-top">
            <strong>{{ displayName(row.patientName) }}</strong>
            <span class="queue-no">原 #{{ row.queueNo ?? '—' }}</span>
          </span>
          <span class="queue-card-meta">挂号 {{ row.registrationId }} · 患者编号 {{ row.patientId }}<template v-if="row.skipReason"> · {{ row.skipReason }}</template></span>
          <span class="queue-card-tags">
            <span class="status-tag wait">已过号</span>
          </span>
        </span>
        <span class="card-call-action">
          <el-button
            size="small"
            type="primary"
            :disabled="!canAccessOutpatientStation || station.submitting.value"
            @click.stop="doRestoreSkipped(row)"
          >
            恢复候诊
          </el-button>
        </span>
      </div>
    </div>

    <div v-if="callResultMatchesVisitDate(station.lastCheckIn.value, visitDate)" class="queue-footer">
      <span class="last-checkin">
        最近签到：{{ station.lastCheckIn.value?.registrationId }}（{{ labelOf(station.lastCheckIn.value?.status) }}）
      </span>
    </div>
  </aside>
</template>

<style scoped>
.queue-panel {
  display: flex;
  flex-direction: column;
  min-width: 0;
  background: color-mix(in oklch, var(--bg) 76%, var(--surface));
  border-right: 1px solid var(--border);
}

.queue-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 18px 16px 12px;
}

.queue-heading h2 {
  margin: 6px 0 0;
  font: 700 17px/1.2 var(--font-display);
}

.queue-total {
  min-width: 28px;
  height: 28px;
  display: grid;
  place-items: center;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent);
  font: 700 12px/1 var(--font-mono);
}

.queue-metrics {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 1px;
  margin: 0 12px 12px;
  border: 1px solid var(--border);
  border-radius: 8px;
  overflow: hidden;
  background: var(--border);
}

.queue-metrics div {
  padding: 9px 4px;
  text-align: center;
  background: var(--surface);
}

.queue-metrics strong {
  display: block;
  font: 700 17px/1 var(--font-mono);
  font-variant-numeric: tabular-nums;
}

.queue-metrics span {
  display: block;
  margin-top: 4px;
  color: var(--muted);
  font-size: 10px;
}

.accent-text {
  color: var(--accent);
}

.success-text {
  color: var(--success);
}

.queue-alert {
  margin: 0 12px 10px;
}

.queue-toolbar {
  display: grid;
  gap: 8px;
  padding: 0 12px 12px;
}

.date-row,
.queue-action-row,
.checkin-row {
  display: flex;
  align-items: center;
  gap: 6px;
}

.queue-date,
.queue-search {
  width: 100%;
  min-width: 0;
  padding: 7px 9px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--surface);
  color: var(--fg);
  font-size: 12px;
  outline: none;
}

.queue-date {
  flex: 1;
  font-family: var(--font-mono);
}

.queue-date:focus,
.queue-search:focus {
  border-color: var(--accent);
  box-shadow: 0 0 0 3px var(--accent-soft);
}

.ghost-btn {
  flex: 0 0 auto;
  padding: 7px 10px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--surface);
  color: var(--fg);
  font-size: 12px;
  cursor: pointer;
}

.ghost-btn:hover:not(:disabled) {
  border-color: var(--accent);
  color: var(--accent);
}

.ghost-btn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.skip-input,
.checkin-row .el-input {
  flex: 1;
  min-width: 0;
}

.pinned-call-wrap {
  margin: 0 12px 10px;
  padding: 10px;
  border: 1px solid color-mix(in oklch, var(--accent) 38%, var(--border));
  border-radius: var(--radius-md);
  background: var(--surface);
  box-shadow: var(--shadow-sm);
}

.pinned-label {
  display: block;
  margin-bottom: 6px;
  color: var(--accent);
  font: 600 10px/1.2 var(--font-mono);
  letter-spacing: 0.06em;
}

.call-card {
  position: relative;
  display: flex;
  align-items: flex-start;
  gap: 8px;
  width: 100%;
  padding: 8px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  color: var(--fg);
  text-align: left;
  cursor: pointer;
}

.call-card:hover {
  background: var(--accent-light);
}

.call-card.active {
  border-color: color-mix(in oklch, var(--accent) 40%, var(--border));
  background: var(--accent-light);
}

.live-dot {
  width: 8px;
  height: 8px;
  margin-top: 4px;
  flex: 0 0 auto;
  border-radius: 50%;
  background: var(--info);
  box-shadow: 0 0 0 3px var(--info-soft);
  animation: pulse 1.8s ease-in-out infinite;
}

.live-dot.calling {
  background: var(--warning);
  box-shadow: 0 0 0 3px var(--warning-soft);
  animation: pulse 1.8s ease-in-out infinite;
}

.live-dot.arrived {
  background: var(--success);
  box-shadow: 0 0 0 3px var(--success-soft);
  animation: none;
}

@keyframes pulse {
  0%, 100% {
    opacity: 1;
  }
  50% {
    opacity: 0.45;
  }
}

.call-card-main,
.queue-card-main {
  display: grid;
  flex: 1;
  min-width: 0;
  gap: 3px;
}

.call-card-top,
.queue-card-top {
  display: flex;
  align-items: center;
  gap: 6px;
}

.call-card-top strong,
.queue-card-top strong {
  font-size: 12px;
}

.queue-no {
  margin-left: auto;
  color: var(--muted);
  font: 11px/1 var(--font-mono);
}

.call-card-meta,
.queue-card-meta {
  color: var(--muted);
  font-size: 11px;
}

.pinned-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 6px;
}

.pinned-actions :deep(.el-button) {
  flex: 1 1 auto;
  min-width: 0;
  margin-left: 0;
  padding: 5px 8px;
}

.queue-list {
  flex: 1;
  min-height: 120px;
  overflow-y: auto;
  padding: 0 8px 8px;
}

.queue-empty {
  display: grid;
  place-items: center;
  gap: 6px;
  min-height: 150px;
  padding: 20px;
  color: var(--muted);
  text-align: center;
  font-size: 12px;
}

.queue-empty strong {
  color: var(--fg);
  font-size: 13px;
}

.queue-card {
  display: flex;
  align-items: flex-start;
  gap: 9px;
  width: 100%;
  padding: 10px 8px;
  margin-bottom: 4px;
  border: 1px solid transparent;
  border-radius: var(--radius-md);
  background: transparent;
  color: var(--fg);
  text-align: left;
  cursor: pointer;
}

.queue-card:hover {
  background: var(--accent-light);
}

.queue-card.active {
  border-color: color-mix(in oklch, var(--accent) 40%, var(--border));
  background: var(--surface);
  box-shadow: var(--shadow-sm);
}

.queue-avatar {
  width: 30px;
  height: 30px;
  flex: 0 0 auto;
  display: grid;
  place-items: center;
  border-radius: 50%;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 12px;
  font-weight: 700;
}

.queue-card-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  margin-top: 2px;
}

.card-call-action {
  flex: 0 0 auto;
}

.skipped-wrap {
  margin: 0 8px 8px;
  padding: 10px 8px 4px;
  border-top: 1px dashed var(--border);
}
.skipped-label {
  display: block;
  margin-bottom: 6px;
  color: var(--warning, #b4690e);
  font-size: 11px;
  font-weight: 600;
}
.skipped-card { cursor: pointer; opacity: 0.92; }
.queue-footer {
  padding: 10px 14px;
  border-top: 1px solid var(--border);
}

.last-checkin {
  color: var(--success);
  font-size: 11px;
}

@media (max-width: 1280px) {
  .queue-panel {
    border-right: 0;
    border-bottom: 1px solid var(--border);
  }
}
</style>
