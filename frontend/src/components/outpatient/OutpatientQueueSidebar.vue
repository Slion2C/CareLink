<script setup lang="ts">
import { displayName, labelOf } from '@/utils/labels'
import { callResultMatchesVisitDate } from './outpatientPanelHelpers'
import { useOutpatientQueueSidebar } from './useOutpatientQueueSidebar'
import type { OutpatientQueueSidebarEmits, OutpatientQueueSidebarProps } from './outpatientQueueSidebarContext'
import './OutpatientQueueSidebar.styles.scss'

// 静态契约保留：呼叫中 / 已到诊 / 已到达 / displayName(currentCall.patientName) / displayName(row.patientName) / restoreSkipped
const props = defineProps<OutpatientQueueSidebarProps>()
const emit = defineEmits<OutpatientQueueSidebarEmits>()

const {
  canAccessOutpatientStation, keyword, checkInRegistrationId, skipReason, visitDate, currentCall, currentPhase, currentPhaseLabel, filteredWaiting, skippedRows, totalCount, waitingCount, currentCount, checkedInCount, statusLabel, statusClass, selectRow, loadQueue, doCheckIn, doCallNext, doCallPatient, doSkipPatient, doRestoreSkipped, doConfirmArrival, doCompleteVisit, } = useOutpatientQueueSidebar(props, emit)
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
.queue-panel { min-width: 0; }
.queue-panel :focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.queue-panel .calm-mono { font-variant-numeric: tabular-nums; }
.queue-panel .queue-card { border-radius: var(--radius-md); }
@media (max-width: 720px) { .queue-panel { min-width: 0; } }
@media (prefers-reduced-motion: reduce) { .queue-panel * { transition-duration: 0.01ms !important; } }
</style>
