import { computed, onMounted, ref, watch } from 'vue'
import { labelOf } from '@/utils/labels'
import { ElMessage } from 'element-plus'
import type { OutpatientCallView } from '@/api/outpatientCall'
import { useRolePermissions } from '@/composables/useRolePermissions'
import {
  callDisplayPhase,
  callResultMatchesVisitDate,
  formatArrivalClock,
  visibleCurrentCall,
} from './outpatientPanelHelpers'
import type { OutpatientQueueSidebarEmits, OutpatientQueueSidebarProps } from './outpatientQueueSidebarContext'

export function useOutpatientQueueSidebar(props: OutpatientQueueSidebarProps, emit: OutpatientQueueSidebarEmits) {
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
    ElMessage.error(props.station.errorMessage.value || '签到失败')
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
    ElMessage.error(props.station.errorMessage.value || '叫号失败')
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
    ElMessage.error(props.station.errorMessage.value || '呼叫失败')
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
    ElMessage.error(props.station.errorMessage.value || '过号失败')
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

  return { canAccessOutpatientStation, keyword, checkInRegistrationId, skipReason, visitDate, currentCall, currentCallArrived, currentPhase, currentPhaseLabel, waitingRows, filteredWaiting, skippedRows, totalCount, waitingCount, currentCount, checkedInCount, statusLabel, statusClass, syncContext, selectRow, loadQueue, doCheckIn, doCallNext, doCallPatient, doSkipPatient, doRestoreSkipped, doConfirmArrival, doCompleteVisit }
}
