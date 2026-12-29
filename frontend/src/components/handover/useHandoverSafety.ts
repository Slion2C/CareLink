import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { labelOf, sanitizeDisplayText, shiftLabel, todayInShanghai } from '@/utils/labels'
import { useRoute, useRouter } from 'vue-router'
import {
  extractAllergyWarnings,
  isAllergyWarningText,
  useClinicalSafety,
} from '@/composables/useClinicalSafety'
import { useRolePermissions } from '@/composables/useRolePermissions'
import { safeMessage } from '@/composables/clinicalAsync'
import { useAuthStore } from '@/stores/auth'
import { consumePendingAiPrefill } from '@/stores/aiPrefill'
import type { Ward } from '@/api/config'
import type { CriticalValueAlert } from '@/api/clinicalSafety'
import { NO_AUTHORIZED_WARD_MESSAGE, visibleWardsForActor } from '@/utils/wardScope'

export function useHandoverSafety() {

const safety = useClinicalSafety()
const { canAckCriticalValue } = useRolePermissions()
const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

const activeTab = ref('critical')
const selectedWardId = ref('')
const criticalFilter = ref({ status: '', sourceType: '' })
const shiftCode = ref('DAY')
const handoverDate = ref(todayInShanghai())
const ackDialogOpen = ref(false)
const ackTarget = ref<CriticalValueAlert | null>(null)
const actionNote = ref('')
const lastAcked = ref<CriticalValueAlert | null>(null)

const unackedCount = computed(() => safety.alerts.value.filter((a) => a.status === 'UNACKED').length)
const escalatedCount = computed(() => safety.alerts.value.filter((a) => a.escalated).length)
const closedCount = computed(() => safety.alerts.value.filter((a) => a.status === 'CLOSED').length)
// wardIds 空不默认全部病区：护士长可见全部本地 ACTIVE 病区，其他角色按科室过滤
const visibleWards = computed<Ward[]>(() => visibleWardsForActor(safety.wards.value, {
  wardIds: auth.wardIds,
  departmentId: auth.departmentId,
  roles: auth.roles,
}))

function normalizeStatusFilter(raw: unknown): '' | 'UNACKED' | 'CLOSED' | null {
  const normalized = String(raw ?? '').trim().toUpperCase()
  if (normalized === 'UNACKED' || normalized === 'CLOSED') return normalized
  if (normalized === '') return ''
  return null
}

function applyStatusFilter(raw: unknown, forceReload = false) {
  const next = normalizeStatusFilter(raw)
  if (next === null) return
  activeTab.value = 'critical'
  const changed = criticalFilter.value.status !== next
  criticalFilter.value.status = next
  if (selectedWardId.value && (changed || forceReload)) {
    void reloadAlerts()
  }
}

let prefillsHandler: (() => void) | null = null

/** 主动播报同一 URL 再次点击时仅派发 ai-prefill：从 sessionStorage 读取目标 status 并重新应用筛选。 */
function consumeAiPrefill() {
  const action = consumePendingAiPrefill((item) => {
    const navigateTo = String(item.navigateTo ?? '')
    const [path] = navigateTo.split('#')[0].split('?')
    return path === '/handover'
  })
  if (!action) return
  const navigateTo = String(action.navigateTo ?? '')
  const [, queryString = ''] = navigateTo.split('#')[0].split('?')
  let status = ''
  if (queryString) {
    status = new URLSearchParams(queryString).get('status') ?? ''
  }
  if (!status && action.payload?.status) {
    status = String(action.payload.status)
  }
  const normalized = normalizeStatusFilter(status)
  if (normalized === 'UNACKED' || normalized === 'CLOSED') {
    applyStatusFilter(normalized, true)
  }
}

onMounted(async () => {
  if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
    prefillsHandler = () => consumeAiPrefill()
    window.addEventListener('ai-prefill', prefillsHandler)
  }
  consumeAiPrefill()
  const initialStatus = String(route.query.status ?? '').trim().toUpperCase()
  if (initialStatus === 'UNACKED' || initialStatus === 'CLOSED') {
    criticalFilter.value.status = initialStatus
  }
  try {
    await safety.loadWards()
    const first = visibleWards.value[0]
    selectedWardId.value = first?.wardId ?? ''
    if (selectedWardId.value) {
      await reloadAll()
    } else {
      safeMessage('error', NO_AUTHORIZED_WARD_MESSAGE)
    }
  } catch {
    safeMessage('error', safety.errorMessage.value || '病区列表加载失败')
  }
})

onBeforeUnmount(() => {
  if (prefillsHandler && typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
    window.removeEventListener('ai-prefill', prefillsHandler)
  }
  prefillsHandler = null
})

watch(
  () => route.query.status,
  (nextStatus) => {
    const normalized = String(nextStatus ?? '').trim().toUpperCase()
    if (normalized === '' || normalized === 'UNACKED' || normalized === 'CLOSED') {
      applyStatusFilter(normalized)
    }
  },
)

function currentAlertFilter() {
  return {
    status: criticalFilter.value.status || undefined,
    sourceType: criticalFilter.value.sourceType || undefined,
  }
}

async function reloadAlerts() {
  if (!selectedWardId.value) {
    return
  }
  try {
    await safety.loadAlerts(selectedWardId.value, currentAlertFilter())
  } catch {
    safeMessage('error', safety.errorMessage.value || '危急值队列加载失败')
  }
}

async function reloadHandover() {
  if (!selectedWardId.value) {
    return
  }
  try {
    await safety.loadHandover(selectedWardId.value, {
      shiftCode: shiftCode.value,
      date: handoverDate.value || undefined,
    })
  } catch {
    safeMessage('error', safety.errorMessage.value || '交接班报告加载失败')
  }
}

async function reloadAll() {
  await Promise.all([reloadAlerts(), reloadHandover()])
}

async function changeWard(wardId: string) {
  selectedWardId.value = wardId
  lastAcked.value = null
  await reloadAll()
}

function openAck(alert: CriticalValueAlert) {
  if (!canAckCriticalValue.value) {
    return
  }
  ackTarget.value = alert
  actionNote.value = ''
  ackDialogOpen.value = true
}

async function confirmAck() {
  if (!ackTarget.value || !selectedWardId.value) {
    return
  }
  const wardAtStart = selectedWardId.value
  const note = actionNote.value.trim()
  if (!note) {
    safeMessage('warning', '请填写处置说明')
    return
  }
  try {
    const acked = await safety.ackAlert(wardAtStart, ackTarget.value.alertId, {
      actionNote: note,
      version: ackTarget.value.version,
    })
    if (selectedWardId.value !== wardAtStart) {
      ackDialogOpen.value = false
      return
    }
    lastAcked.value = acked
    ackDialogOpen.value = false
    safeMessage('success', '危急值已签收处置')
    void reloadHandover()
    if (criticalFilter.value.status) {
      void reloadAlerts()
    }
  } catch {
    if (selectedWardId.value === wardAtStart) {
      safeMessage('error', safety.errorMessage.value || '危急值签收失败')
    }
  }
}

function openEmrDraft(alert: CriticalValueAlert) {
  const query: Record<string, string> = { category: 'INPATIENT' }
  if (alert.linkedEmrRecordId) {
    query.recordId = alert.linkedEmrRecordId
  }
  if (alert.encounterId) {
    query.encounterId = alert.encounterId
  }
  void router.push({ path: '/emr', query })
}

function flagLabel(flag: string): string {
  return sanitizeDisplayText(flag)
}

function statusLabel(status: string): string {
  if (status === 'UNACKED') return '待签收'
  if (status === 'ACKED') return '已签收'
  if (status === 'CLOSED') return '已闭环'
  return labelOf(status)
}

function statusTagType(status: string): 'danger' | 'warning' | 'success' | 'info' {
  if (status === 'UNACKED') return 'danger'
  if (status === 'ACKED') return 'warning'
  if (status === 'CLOSED') return 'success'
  return 'info'
}

// 班次文案全站统一走 shiftLabel（白班/小夜班/大夜班）

  return { safety, canAckCriticalValue, auth, route, router, activeTab, selectedWardId, criticalFilter, shiftCode, handoverDate, ackDialogOpen, ackTarget, actionNote, lastAcked, unackedCount, escalatedCount, closedCount, visibleWards, normalizeStatusFilter, applyStatusFilter, consumeAiPrefill, currentAlertFilter, reloadAlerts, reloadHandover, reloadAll, changeWard, openAck, confirmAck, openEmrDraft, flagLabel, statusLabel, statusTagType, extractAllergyWarnings, isAllergyWarningText }
}
