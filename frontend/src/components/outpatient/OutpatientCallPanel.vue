<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { displayName, labelOf } from '@/utils/labels'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useOutpatientCall, type OutpatientCallStation } from '@/composables/useOutpatientCall'
import { useRolePermissions } from '@/composables/useRolePermissions'
import { callResultMatchesVisitDate, visibleCurrentCall } from './outpatientPanelHelpers'

const props = defineProps<{
  station: OutpatientCallStation
  registrationId: string
  patientId: string
}>()

const emit = defineEmits<{
  (e: 'update:registrationId', value: string): void
  (e: 'update:patientId', value: string): void
}>()

const router = useRouter()
const { canAccessOutpatientStation } = useRolePermissions()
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

const visibleWaiting = computed(() => {
  const queue = props.station.queue.value
  if (!queue || queue.visitDate !== props.station.activeVisitDate.value) {
    return []
  }
  return queue.waiting
})

function syncContext(registrationId: string, patientId: string) {
  emit('update:registrationId', registrationId)
  emit('update:patientId', patientId)
}

function selectCurrentContext() {
  const call = currentCall.value
  if (!call) {
    ElMessage.warning('当前没有可选的接诊患者')
    return
  }
  syncContext(call.registrationId, call.patientId)
  ElMessage.success('已切换当前接诊上下文')
}

function openConsultations() {
  void router.push({
    path: '/consultations',
    query: {
      category: 'OUTPATIENT',
      registrationId: props.registrationId,
      patientId: props.patientId,
    },
  })
}

function openEmr() {
  void router.push({
    path: '/emr',
    query: {
      category: 'OUTPATIENT',
      registrationId: props.registrationId,
      patientId: props.patientId,
    },
  })
}

async function loadQueue() {
  try {
    await props.station.loadQueue(visitDate.value)
  } catch {
    // 错误提示由 composable 保留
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
    // 错误提示由 composable 保留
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
    // 错误提示由 composable 保留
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
    // 错误提示由 composable 保留
  }
}

async function doSkipPatient(registrationId: string) {
  if (!canAccessOutpatientStation.value) {
    return
  }
  const requestDate = visitDate.value
  try {
    await props.station.skipPatient(registrationId, skipReason.value)
    if (visitDate.value === requestDate) {
      await loadQueue()
    }
  } catch {
    // 错误提示由 composable 保留
  }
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
  <div class="outpatient-panel calm-panel">
    <el-alert
      v-if="station.errorMessage.value"
      type="error"
      :closable="false"
      show-icon
      :title="station.errorMessage.value"
    />

    <div class="panel-toolbar">
      <el-date-picker
        v-model="visitDate"
        type="date"
        value-format="YYYY-MM-DD"
        placeholder="就诊日期"
        style="width: 160px"
      />
      <el-button :loading="station.loading.value" @click="loadQueue">刷新候诊队列</el-button>
      <el-input
        v-model="checkInRegistrationId"
        placeholder="登记号/挂号单号"
        style="width: 180px"
      />
      <el-button
        type="primary"
        :disabled="!canAccessOutpatientStation || station.submitting.value"
        :loading="station.submitting.value"
        @click="doCheckIn"
      >
        代签到
      </el-button>
      <el-button
        type="success"
        :disabled="!canAccessOutpatientStation || station.submitting.value"
        @click="doCallNext"
      >
        叫下一位
      </el-button>
    </div>

    <div class="current-call">
      <div class="section-title">当前叫号</div>
      <el-card v-if="currentCall" shadow="never">
        <div class="call-card">
          <div>
            <strong>{{ displayName(currentCall.patientName) }}</strong>
            <span class="muted">挂号单 {{ currentCall.registrationId }} · 患者编号 {{ currentCall.patientId }} · 队列号 {{ currentCall.queueNo ?? '—' }}</span>
            <el-tag size="small" style="margin-left: 8px">{{ labelOf(currentCall.status) }}</el-tag>
          </div>
          <div class="call-actions">
            <el-button size="small" type="primary" :disabled="!canAccessOutpatientStation" @click="doCallPatient(currentCall.registrationId, currentCall.patientId)">
              重呼
            </el-button>
            <el-button size="small" @click="selectCurrentContext">选为当前接诊上下文</el-button>
            <el-button size="small" @click="openConsultations">医生问病</el-button>
            <el-button size="small" @click="openEmr">电子病历</el-button>
          </div>
        </div>
        <p
          v-if="callResultMatchesVisitDate(station.lastCall.value, station.activeVisitDate.value)"
          class="muted"
        >
          最近叫号：{{ station.lastCall.value?.registrationId }}（{{ labelOf(station.lastCall.value?.status) }}，第 {{ station.lastCall.value?.callCount }} 次）
        </p>
      </el-card>
      <el-empty v-else description="暂无当前叫号" :image-size="60" />
    </div>

    <div class="waiting">
      <div class="section-title">候诊队列</div>
      <el-table :data="visibleWaiting" border stripe>
        <el-table-column prop="queueNo" label="队列号" width="90" />
        <el-table-column prop="registrationId" label="挂号单号" width="140" />
        <el-table-column prop="patientId" label="患者编号" width="120" />
        <el-table-column label="状态" width="120"><template #default="{ row }">{{ labelOf(row.status) }}</template></el-table-column>
        <el-table-column label="操作">
          <template #default="{ row }">
            <el-button
              size="small"
              type="primary"
              :disabled="!canAccessOutpatientStation || station.submitting.value"
              @click="doCallPatient(row.registrationId, row.patientId)"
            >
              叫号
            </el-button>
            <el-input
              v-model="skipReason"
              size="small"
              placeholder="过号原因"
              style="width: 140px; margin: 0 6px"
            />
            <el-button
              size="small"
              type="warning"
              :disabled="!canAccessOutpatientStation || station.submitting.value"
              @click="doSkipPatient(row.registrationId)"
            >
              跳过
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-alert
        v-if="callResultMatchesVisitDate(station.lastCheckIn.value, station.activeVisitDate.value)"
        type="success"
        :closable="false"
        style="margin-top: 8px"
        :title="`最近签到：挂号 ${station.lastCheckIn.value?.registrationId}（${labelOf(station.lastCheckIn.value?.status)}）`"
      />
    </div>
  </div>
</template>

<style scoped>
.outpatient-panel { display: flex; flex-direction: column; gap: 16px; }
.panel-toolbar { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.section-title { font-weight: 600; margin-bottom: 8px; color: var(--fg); }
.call-card { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; }
.call-actions { display: flex; flex-wrap: wrap; gap: 6px; }
.muted { color: var(--muted, #6b7280); font-size: 12px; margin-left: 8px; font-family: var(--font-mono); }
.calm-panel :deep(.el-card) {
  border-color: var(--border);
  border-radius: var(--radius-lg);
  box-shadow: none;
}
.calm-panel :deep(.el-tag) { border-radius: 999px; }
</style>
