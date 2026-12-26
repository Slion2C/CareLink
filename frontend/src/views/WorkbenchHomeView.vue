<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { displayName, fmtDateTime, labelOf, nameWithId } from '@/utils/labels'
import { useRouter } from 'vue-router'
import { listCriticalValues } from '@/api/clinicalSafety'
import type { CriticalValueAlert } from '@/api/clinicalSafety'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppShell from '@/components/AppShell.vue'
import QcGatingPanel from '@/components/qc/QcGatingPanel.vue'
import WorkbenchDashboard from '@/components/WorkbenchDashboard.vue'
import { useAuthStore } from '@/stores/auth'
import { useRolePermissions } from '@/composables/useRolePermissions'
import { useWorkbench } from '@/composables/useWorkbench'
import { useQualityControl, type QcRow } from '@/composables/useQualityControl'
import { collectAndEmitProactiveBriefing } from '@/composables/proactiveUrgentBriefing'
import { useInpatientContextStore } from '@/stores/inpatientContext'
import { useEmrEditorStore } from '@/stores/emrEditor'
import type { BedResource, Ward } from '@/api/config'
import type { DoctorCandidate, Encounter } from '@/api/encounters'
import {
  computeBedSummary,
  filterEncounters,
  formatAdmissionType,
  formatBedDisplay,
  formatEncounterStatus,
  formatRoleLabels,
  type BedDisplayInfo,
  type EncounterFilterCriteria,
} from '@/components/workbench/workbenchHelpers'
import { emptyWriteKey, resetWriteKey, stableWriteKey } from '@/utils/stableWriteKey'
import { DOCTOR_OPTIONS, SPECIALTY_OPTIONS } from '@/utils/clinicalDictionaries'
import { fetchCareLevels, type CareLevel } from '@/api/config'

const auth = useAuthStore()
const router = useRouter()
const workbench = useWorkbench()
const inpatientContext = useInpatientContextStore()
const emrEditorStore = useEmrEditorStore()
const {
  canAdmit,
  canTransferOrReissue,
  canRecommendDoctor,
  canAssignDoctor,
  canAcceptDoctor,
  canQcReturnEmr,
  navAdmissions,
  navBeds,
  navOrders,
  navNursing,
  navEmr,
  navQc,
  navDischarge,
  navHandover,
} = useRolePermissions()

const criticalAlerts = ref(0)
const unackedCriticalList = ref<CriticalValueAlert[]>([])
const resolvedAlertWardIds = ref<string[]>([])
const criticalAlertsLoadFailed = ref(false)
const qcForSign = useQualityControl()
const canSignInpatient = computed(() => auth.roles.includes('ATTENDING') || auth.roles.includes('CHIEF'))
const needsQcSignData = computed(() => (
  navQc.value
  || canSignInpatient.value
  || auth.roles.some((role) => ['RESIDENT', 'ATTENDING', 'CHIEF', 'QC_OFFICER'].includes(role))
))
const visibleWardAvailableBeds = computed<number | undefined>(() => {
  const wards = workbench.wards.value ?? []
  const beds = workbench.wardBeds.value ?? []
  if (wards.length === 0 || beds.length === 0) {
    return undefined
  }
  const visibleWardIds = new Set(wards.map((ward) => String(ward.wardId)))
  return beds.filter((bed) => (
    visibleWardIds.has(String(bed.wardId))
    && String(bed.status ?? '').toUpperCase() === 'AVAILABLE'
  )).length
})
const pendingSignCount = computed(() => qcForSign.rows.value.filter((r) => r.status === 'DRAFT' || r.status === 'PENDING_SIGN').length)
let criticalAlertSeq = 0
let proactiveSeq = 0
let unmounted = false
let qcReloadPromise: Promise<void> | null = null
const filterStatus = ref<EncounterFilterCriteria['status']>('ALL')
const keyword = ref('')
const detailTab = ref('timeline')
const drawerOpen = ref(false)
const qcPanelRef = ref<{ refresh: () => Promise<void> | void } | null>(null)
const attendingDoctorId = ref('')
const residentDoctorId = ref('')
const careLevelId = ref('')
const transferBedId = ref('')
const transferReason = ref('')
const reissueReason = ref('')
const careLevels = ref<CareLevel[]>([])
const assignDoctorId = ref('')
const assignRole = ref('ATTENDING')
const specialtyCode = ref('')
const includeWorkload = ref(true)
const admitKey = reactive(emptyWriteKey())
const transferKey = reactive(emptyWriteKey())
const reissueKey = reactive(emptyWriteKey())
const recommendKey = reactive(emptyWriteKey())
const assignKey = reactive(emptyWriteKey())
const acceptKey = reactive(emptyWriteKey())
const confirmKey = reactive(emptyWriteKey())
const rejectKey = reactive(emptyWriteKey())

const roleLabels = computed(() => formatRoleLabels(auth.roles))
const primaryRoleLabel = computed(() => {
  const order = ['住院医师', '主治医师', '主任医师', '护士长', '护士', '质控员', '管理员']
  return order.find((x) => roleLabels.value.includes(x)) || roleLabels.value[0] || '医护'
})
const workbenchTitle = computed(() => `${primaryRoleLabel.value}工作台`)
const rolePersona = computed(() => {
  const r = auth.roles
  if (r.includes('HEAD_NURSE')) return { mission: '接收新患者、分配床位、统筹护理排班', focus: '先处理待接收申请与空床' }
  if (r.includes('NURSE')) return { mission: '校对医嘱、执行护理任务、观察病情变化', focus: '先校对新医嘱，再按时间执行护理任务' }
  if (r.includes('QC_OFFICER')) return { mission: '抽检病历质量、退回缺陷文书、跟踪整改', focus: '先看门控未通过的文书' }
  if (r.includes('ADMIN')) return { mission: '维护模板、路径、字典与基础配置', focus: '配置变更会影响全院使用，谨慎操作' }
  if (r.includes('CHIEF')) return { mission: '三级查房终审、疑难病例把关、床位调配裁决', focus: '先终审待签病历与危急值' }
  if (r.includes('ATTENDING')) return { mission: '审签病历、复核高危医嘱、把关出院', focus: '先审签住院医师提交的病历' }
  return { mission: '管床查房、开立医嘱、书写病历、发起出院', focus: '先看危急值与我的在管患者' }
})
const greeting = computed(() => {
  const h = new Date().getHours()
  return h < 6 ? '夜班辛苦了' : h < 12 ? '上午好' : h < 18 ? '下午好' : '晚上好'
})
const patientSectionTitle = computed(() => {
  const r = auth.roles
  if (r.includes('NURSE') && !r.includes('HEAD_NURSE')) return '我负责的患者'
  if (r.includes('QC_OFFICER')) return '抽检范围患者'
  if (r.includes('ADMIN')) return '在院患者概览'
  return '我的在管患者'
})

const bedMap = computed(() => new Map<string, BedResource>(
  (workbench.wardBeds.value ?? []).map((bed) => [String(bed.bedId), bed]),
))
const wardMap = computed(() => new Map<string, Ward>(
  (workbench.wards.value ?? []).map((ward) => [String(ward.wardId), ward]),
))

// 医生选择器：推荐候选 + 已分派医生 + 医生字典并集，显示姓名职称、提交编号
const doctorOptions = computed(() => {
  const map = new Map<string, string>()
  for (const item of DOCTOR_OPTIONS) map.set(item.value, item.label)
  for (const item of workbench.doctorAssignments.value) {
    if (item.doctorId) map.set(String(item.doctorId), item.doctorName || map.get(String(item.doctorId)) || '医生')
  }
  for (const item of workbench.recommendation.value?.candidates ?? []) {
    map.set(String(item.doctorId), item.doctorName || map.get(String(item.doctorId)) || '医生')
  }
  return [...map.entries()].map(([value, label]) => ({ value, label }))
})
const availableBedOptions = computed(() => (workbench.wardBeds.value ?? [])
  .filter((bed) => String(bed.status ?? '').toUpperCase() === 'AVAILABLE')
  .map((bed) => ({
    value: String(bed.bedId),
    label: `${wardMap.value.get(String(bed.wardId))?.wardName ?? '病区'} · ${bed.roomNo || ''}房 ${bed.bedCode}床`,
  })))
const visibleWardBadges = computed(() => {
  const wards = workbench.wards.value ?? []
  if (!auth.wardIds || auth.wardIds.length === 0) {
    return wards.slice(0, 4).map((ward) => `${ward.wardCode} ${ward.wardName}`)
  }
  const allowed = new Set(auth.wardIds.map((id) => String(id).trim()).filter(Boolean))
  const matched = wards.filter((ward) =>
    allowed.has(String(ward.wardId)) || allowed.has(String(ward.wardCode)))
  if (matched.length > 0) {
    return matched.map((ward) => `${ward.wardCode} ${ward.wardName}`)
  }
  return auth.wardIds.map((id) => String(id)).filter(Boolean)
})

const todayText = computed(() => {
  const now = new Date()
  const year = now.getFullYear()
  const month = String(now.getMonth() + 1).padStart(2, '0')
  const day = String(now.getDate()).padStart(2, '0')
  return `${year}-${month}-${day}`
})

const bedSummary = computed(() => computeBedSummary(
  workbench.inHospitalCount.value,
  workbench.emptyBedCount.value,
  workbench.wardBeds.value,
))

const filteredEncounters = computed(() => filterEncounters(
  workbench.encounters.value,
  { status: filterStatus.value, keyword: keyword.value },
  bedMap.value,
  wardMap.value,
))

const hasActiveFilter = computed(() =>
  filterStatus.value !== 'ALL' || keyword.value.trim().length > 0)

const todos = computed(() => {
  const r = auth.roles
  const all = [
    ...(canSignInpatient.value ? [{ key: 'sign', label: '待我审签病历', count: pendingSignCount.value, hint: '前往电子病历审签' }] : []),
    { key: 'critical', label: '未签收危急值', count: criticalAlerts.value, hint: '前往危急值与交接班' },
    { key: 'pending', label: '待接收院申请', count: workbench.pendingAcceptCount.value, hint: '前往入院申请与接收' },
    { key: 'pre-admission', label: '预住院待正式入院', count: workbench.preAdmissionCount.value, hint: '筛选预住院患者' },
  ]
  // 按岗位只留自己真正要处理的待办，避免无关数字干扰
  if (r.includes('ADMIN')) return []
  if (r.includes('QC_OFFICER')) return all.filter((t) => t.key === 'sign' || t.key === 'critical')
  if (r.includes('NURSE') && !r.includes('HEAD_NURSE')) return all.filter((t) => t.key === 'critical')
  if (r.includes('RESIDENT') && !canSignInpatient.value) return all.filter((t) => t.key !== 'pending')
  return all
})

const quickModules = computed(() => [
  { key: 'beds', label: '病区床位', path: '/beds', visible: navBeds.value },
  { key: 'orders', label: '住院医嘱', path: '/orders', visible: navOrders.value },
  { key: 'nursing', label: '护理任务', path: '/nursing', visible: navNursing.value },
  { key: 'emr', label: '电子病历', path: '/emr', visible: navEmr.value },
  { key: 'qc', label: '质控看板', path: '/qc', visible: navQc.value },
  { key: 'discharge', label: '出院结算', path: '/discharge', visible: navDischarge.value },
].filter((item) => item.visible))

const detailBed = computed<BedDisplayInfo | null>(() => {
  const row = workbench.detail.value
  return row ? resolveBed(row) : null
})

const qcBedInfo = computed<Record<string, { bedLabel: string; wardLabel: string }>>(() => {
  const info: Record<string, { bedLabel: string; wardLabel: string }> = {}
  for (const encounter of workbench.encounters.value) {
    const resolved = resolveBed(encounter)
    info[encounter.encounterId] = {
      bedLabel: resolved.isFallbackId ? (resolved.bedLabel || '未分床') : resolved.bedLabel,
      wardLabel: resolved.wardLabel,
    }
  }
  return info
})

function resolveBed(row: Pick<Encounter, 'bedId' | 'wardId'>): BedDisplayInfo {
  return formatBedDisplay(row.bedId, row.wardId, bedMap.value, wardMap.value)
}

function tagTypeOf(tone: ReturnType<typeof formatEncounterStatus>['tone']): 'success' | 'warning' | 'info' {
  return tone === 'neutral' ? 'info' : tone
}

function clearFilters() {
  filterStatus.value = 'ALL'
  keyword.value = ''
}

function handleTodoClick(key: string) {
  if (key === 'sign') {
    void router.push('/emr')
  } else if (key === 'critical') {
    void router.push('/handover')
  } else if (key === 'pending') {
    void router.push('/admissions')
  } else {
    filterStatus.value = 'PRE_ADMISSION'
  }
}

function openQcRecord(row: QcRow) {
  const encounter = workbench.encounters.value.find((item) => item.encounterId === row.encounterId)
  if (encounter) {
    const resolved = resolveBed(encounter)
    inpatientContext.setCurrent({
      encounterId: encounter.encounterId,
      patientId: encounter.patientId,
      inpatientNo: encounter.inpatientNo,
      wardId: encounter.wardId ?? null,
      bedCode: resolved.isFallbackId ? null : (resolved.bedLabel === '未分床' ? null : resolved.bedLabel),
    })
  } else {
    inpatientContext.setCurrent({
      encounterId: row.encounterId,
      patientId: row.patientId,
      inpatientNo: row.inpatientNo,
      wardId: row.wardId || null,
      bedCode: row.bedId ?? null,
    })
  }
  emrEditorStore.adoptTrack('INPATIENT')
  emrEditorStore.encounterId = row.encounterId
  void router.push({
    path: '/emr',
    query: {
      category: 'INPATIENT',
      encounterId: row.encounterId,
      recordId: row.recordId,
    },
  })
}

function navigateWithEncounter(row: Encounter, target: 'emr' | 'orders' | 'beds' | 'discharge') {
  const resolved = resolveBed(row)
  inpatientContext.setCurrent({
    encounterId: row.encounterId,
    patientId: row.patientId,
    inpatientNo: row.inpatientNo,
    wardId: row.wardId ?? null,
    bedCode: resolved.isFallbackId ? null : (resolved.bedLabel === '未分床' ? null : resolved.bedLabel),
  })
  if (target === 'emr') {
    emrEditorStore.adoptTrack('INPATIENT')
    emrEditorStore.encounterId = row.encounterId
    void router.push('/emr')
    return
  }
  void router.push({
    path: `/${target}`,
    query: { encounterId: row.encounterId },
  })
}

async function loadCriticalAlerts() {
  const seq = ++criticalAlertSeq
  let wardIds = Array.from(new Set(
    workbench.encounters.value
      .map((row) => String(row.wardId ?? '').trim())
      .filter((id) => id.length > 0),
  ))
  if (wardIds.length === 0) {
    const wards = workbench.wards.value ?? []
    const allowed = new Set((auth.wardIds ?? []).map((id) => String(id).trim()).filter(Boolean))
    const matched = allowed.size > 0
      ? wards.filter((ward) => allowed.has(String(ward.wardId)) || allowed.has(String(ward.wardCode)))
      : []
    const targets = matched.length > 0 ? matched : wards.slice(0, 1)
    wardIds = targets.map((ward) => String(ward.wardId)).filter((id) => id.length > 0)
  }
  if (wardIds.length === 0) {
    if (seq === criticalAlertSeq) {
      criticalAlerts.value = 0
      unackedCriticalList.value = []
      resolvedAlertWardIds.value = []
      criticalAlertsLoadFailed.value = false
    }
    return
  }
  const settled = await Promise.allSettled(
    wardIds.map((wardId) => listCriticalValues(wardId, { status: 'UNACKED' })),
  )
  if (seq !== criticalAlertSeq) {
    return
  }
  const collected: CriticalValueAlert[] = []
  let loadFailed = false
  for (const result of settled) {
    if (result.status === 'fulfilled' && Array.isArray(result.value)) {
      collected.push(...result.value)
    } else if (result.status === 'rejected') {
      loadFailed = true
    }
  }
  criticalAlertsLoadFailed.value = loadFailed
  unackedCriticalList.value = collected
  resolvedAlertWardIds.value = wardIds
  criticalAlerts.value = collected.length
}

function ensureQcSignLoaded(): Promise<void> {
  if (!qcReloadPromise) {
    qcReloadPromise = qcForSign.reload().finally(() => {
      qcReloadPromise = null
    })
  }
  return qcReloadPromise
}

async function refreshAll() {
  const seq = ++proactiveSeq
  try {
    await workbench.loadOverview()
  } catch {
    ElMessage.error(workbench.errorMessage.value || '工作台加载失败')
  }
  await workbench.loadWardBedDirectory(auth.wardIds)
  await loadCriticalAlerts()
  if (navQc.value) {
    await qcPanelRef.value?.refresh()
  }
  if (needsQcSignData.value) {
    // 每次刷新都重新拉取最新质控/审签数据（并发 Promise 去重，不因已有旧 rows 而跳过）
    await ensureQcSignLoaded()
  }
  if (unmounted || seq !== proactiveSeq) {
    return
  }
  const encounterIds = workbench.encounters.value
    .filter((row) => row.status === 'IN_HOSPITAL')
    .map((row) => String(row.encounterId))
  void collectAndEmitProactiveBriefing({
    userId: auth.userId,
    roles: auth.roles,
    workspace: auth.workspace,
    wardIds: resolvedAlertWardIds.value,
    encounterIds,
    // 满床口径仅使用当前登录人可见病区的实际 AVAILABLE 床位数；未加载到病区/床位目录则 undefined 不虚报
    emptyBedCount: visibleWardAvailableBeds.value,
    criticalAlerts: unackedCriticalList.value,
    criticalAlertsFailed: criticalAlertsLoadFailed.value,
    getQcRows: () => qcForSign.rows.value,
    ensureQcRowsLoaded: ensureQcSignLoaded,
    forceReloadQc: false,
    isStale: () => unmounted || seq !== proactiveSeq,
  })
}

onMounted(() => { if (needsQcSignData.value) void ensureQcSignLoaded() })
onMounted(() => {
  void refreshAll()
  void fetchCareLevels().then((rows) => { careLevels.value = rows }).catch(() => { careLevels.value = [] })
})
onBeforeUnmount(() => {
  unmounted = true
  proactiveSeq += 1
})

async function openRow(row: Encounter) {
  try {
    await workbench.openEncounter(row.encounterId)
    attendingDoctorId.value = row.attendingDoctorId || ''
    residentDoctorId.value = row.residentDoctorId || ''
    careLevelId.value = row.careLevelId || ''
    detailTab.value = 'timeline'
    drawerOpen.value = true
  } catch {
    ElMessage.error(workbench.errorMessage.value || '详情加载失败')
  }
}

function requireText(value: string, label: string, max = 500): string | null {
  const text = value.trim()
  if (!text) {
    ElMessage.warning(`请填写${label}`)
    return null
  }
  if (text.length > max) {
    ElMessage.warning(`${label}不能超过 ${max} 字`)
    return null
  }
  return text
}

async function admit() {
  const row = workbench.detail.value
  if (!row) {
    return
  }
  const payload = {
    attendingDoctorId: attendingDoctorId.value.trim() || undefined,
    residentDoctorId: residentDoctorId.value.trim() || undefined,
    careLevelId: careLevelId.value.trim() || undefined,
    version: row.version,
  }
  const key = stableWriteKey(admitKey, { encounterId: row.encounterId, ...payload })
  try {
    await workbench.admit(row.encounterId, payload, key)
    resetWriteKey(admitKey)
    ElMessage.success('已正式入院')
  } catch {
    ElMessage.error(workbench.errorMessage.value || '入院失败')
  }
}

async function transfer() {
  const row = workbench.detail.value
  if (!row) {
    return
  }
  const bedId = requireText(transferBedId.value, '目标床位', 32)
  const reason = requireText(transferReason.value, '转床原因')
  if (!bedId || !reason) {
    return
  }
  const payload = { targetBedId: bedId, reason, version: row.version }
  const key = stableWriteKey(transferKey, { encounterId: row.encounterId, ...payload })
  try {
    await workbench.transfer(row.encounterId, payload, key)
    resetWriteKey(transferKey)
    ElMessage.success('已转床')
  } catch {
    ElMessage.error(workbench.errorMessage.value || '转床失败')
  }
}

async function reissue() {
  const row = workbench.detail.value
  if (!row) {
    return
  }
  const reason = requireText(reissueReason.value, '重发原因')
  if (!reason) {
    return
  }
  const key = stableWriteKey(reissueKey, { encounterId: row.encounterId, reason, version: row.version })
  try {
    await workbench.reissue(row.encounterId, reason, row.version, key)
    resetWriteKey(reissueKey)
    ElMessage.success('已重发住院号')
  } catch {
    ElMessage.error(workbench.errorMessage.value || '重发失败')
  }
}

async function recommend() {
  const row = workbench.detail.value
  if (!row) {
    return
  }
  if (!row.admittingDepartmentId) {
    ElMessage.warning('当前住院记录没有入院科室，不能推荐医生')
    return
  }
  const payload = {
    departmentId: row.admittingDepartmentId,
    specialtyCode: specialtyCode.value.trim() || undefined,
    includeWorkload: includeWorkload.value,
  }
  const key = stableWriteKey(recommendKey, { encounterId: row.encounterId, ...payload })
  try {
    await workbench.recommendDoctor(row.encounterId, payload, key)
    resetWriteKey(recommendKey)
  } catch {
    ElMessage.error(workbench.errorMessage.value || '推荐失败')
  }
}

function pickCandidate(candidate: DoctorCandidate) {
  assignDoctorId.value = candidate.doctorId
}

async function assignDoctor() {
  const row = workbench.detail.value
  if (!row) {
    return
  }
  const doctorId = requireText(assignDoctorId.value, '医生', 32)
  const role = assignRole.value.trim()
  if (!doctorId) {
    return
  }
  if (role !== 'ATTENDING' && role !== 'RESIDENT') {
    ElMessage.warning('请选择医生角色')
    return
  }
  const recommendation = workbench.recommendation.value
  const fromRecommendation = recommendation?.candidates.some((item) => item.doctorId === doctorId) ?? false
  const payload = {
    doctorId,
    role,
    recommendationId: fromRecommendation ? recommendation?.recommendationId : undefined,
  }
  const key = stableWriteKey(assignKey, { encounterId: row.encounterId, ...payload })
  try {
    const assigned = await workbench.assignDoctor(row.encounterId, payload, key)
    resetWriteKey(assignKey)
    ElMessage.success(assigned.status === 'PENDING' ? '已分派，待主任确认后生效' : '已分派医生')
  } catch {
    ElMessage.error(workbench.errorMessage.value || '分派失败')
  }
}

const canConfirmDoctor = computed(() => auth.roles.includes('CHIEF'))
const canRejectDoctor = computed(() => auth.roles.some((role) => ['RESIDENT', 'ATTENDING', 'CHIEF'].includes(role)))

async function confirmDoctor(assignmentId: string, version?: number) {
  const row = workbench.detail.value
  if (!row) {
    return
  }
  const key = stableWriteKey(confirmKey, { assignmentId, version })
  try {
    await workbench.confirmDoctor(assignmentId, row.encounterId, version, key)
    resetWriteKey(confirmKey)
    ElMessage.success('医生分配已确认生效')
  } catch {
    ElMessage.error(workbench.errorMessage.value || '确认失败')
  }
}

async function rejectDoctor(assignmentId: string, version?: number) {
  const row = workbench.detail.value
  if (!row) {
    return
  }
  let reason: string
  try {
    const result = await ElMessageBox.prompt('请填写拒接原因（必填，将留痕）', '拒接医生分配', {
      confirmButtonText: '确认拒接',
      cancelButtonText: '取消',
      inputValidator: (value: string) => (value?.trim() ? true : '拒接原因不能为空'),
    })
    reason = result.value.trim()
  } catch {
    return
  }
  const key = stableWriteKey(rejectKey, { assignmentId, version, reason })
  try {
    await workbench.rejectDoctor(assignmentId, row.encounterId, reason, version, key)
    resetWriteKey(rejectKey)
    ElMessage.success('已拒接该分配，可重新分配')
  } catch {
    ElMessage.error(workbench.errorMessage.value || '拒接失败')
  }
}

async function acceptDoctor(assignmentId: string, version?: number) {
  const row = workbench.detail.value
  if (!row) {
    return
  }
  const key = stableWriteKey(acceptKey, { assignmentId, version })
  try {
    await workbench.acceptDoctor(assignmentId, row.encounterId, version, key)
    resetWriteKey(acceptKey)
    ElMessage.success('已接诊')
  } catch {
    ElMessage.error(workbench.errorMessage.value || '接诊失败')
  }
}
</script>

<template>
  <AppShell title="住院工作台">
    <div class="workbench-page">
      <section class="summary-bar">
        <div class="summary-left">
          <div class="summary-title-row">
            <div>
              <span class="eyebrow">{{ greeting }} · {{ rolePersona.mission }}</span>
              <h1>{{ workbenchTitle }}</h1>
              <p class="persona-focus">{{ rolePersona.focus }}</p>
            </div>
            <div class="identity-pills">
              <span class="identity-pill">{{ auth.username || '未登录' }}</span>
              <span
                v-for="role in roleLabels"
                :key="role"
                class="identity-pill role-pill"
              >{{ role }}</span>
            </div>
          </div>
          <div class="summary-meta">
            <span
              v-for="ward in visibleWardBadges"
              :key="ward"
              class="ward-badge"
            >{{ ward }}</span>
            <span class="meta-clock calm-mono">今日 {{ todayText }}</span>
            <span class="meta-clock calm-mono">最近同步 {{ workbench.lastLoadedAt.value || '—' }}</span>
          </div>
        </div>
        <div class="summary-actions">
          <el-button
            size="small"
            :loading="workbench.loading.value"
            @click="refreshAll"
          >
            刷新
          </el-button>
          <el-button
            v-if="navAdmissions"
            size="small"
            @click="router.push('/admissions')"
          >
            入院申请
          </el-button>
          <el-button
            v-if="navBeds"
            size="small"
            @click="router.push('/beds')"
          >
            病区床位图
          </el-button>
          <el-button
            v-if="navHandover"
            size="small"
            @click="router.push('/handover')"
          >
            危急值交接
            <span v-if="criticalAlerts > 0" class="critical-badge">{{ criticalAlerts }}</span>
          </el-button>
        </div>
      </section>

      <el-alert
        v-if="criticalAlerts > 0"
        type="error"
        show-icon
        :closable="false"
        :title="`有 ${criticalAlerts} 条危急值未签收，请优先处置`"
        class="alert-banner"
        @click="router.push('/handover')"
      />

      <p v-if="workbench.errorMessage.value" class="error-line">{{ workbench.errorMessage.value }}</p>

      <section class="kpi-grid" v-loading="workbench.loading.value">
        <button
          type="button"
          class="kpi-card"
          :class="{ active: filterStatus === 'IN_HOSPITAL' }"
          @click="filterStatus = 'IN_HOSPITAL'"
        >
          <span class="kpi-label">在院患者</span>
          <strong class="calm-mono">{{ workbench.inHospitalCount.value }}</strong>
          <small>点击筛选在院患者</small>
        </button>
        <button
          type="button"
          class="kpi-card"
          :class="{ active: filterStatus === 'PRE_ADMISSION' }"
          @click="filterStatus = 'PRE_ADMISSION'"
        >
          <span class="kpi-label">预住院待办</span>
          <strong class="calm-mono warning-text">{{ workbench.preAdmissionCount.value }}</strong>
          <small>点击筛选预住院患者</small>
        </button>
        <button
          type="button"
          class="kpi-card"
          :disabled="!navAdmissions"
          @click="navAdmissions && router.push('/admissions')"
        >
          <span class="kpi-label">待审入院申请</span>
          <strong class="calm-mono">{{ workbench.pendingAcceptCount.value }}</strong>
          <small>{{ navAdmissions ? '前往入院申请与接收' : '当前角色仅查看' }}</small>
        </button>
        <button
          type="button"
          class="kpi-card"
          :disabled="!navBeds"
          @click="navBeds && router.push('/beds')"
        >
          <span class="kpi-label">可用空床</span>
          <strong class="calm-mono success-text">{{ workbench.emptyBedCount.value }}</strong>
          <small>实时占用率 <span class="calm-mono">{{ bedSummary.occupancyRate }}%</span></small>
        </button>
      </section>

      <QcGatingPanel
        v-if="navQc && (auth.roles.includes('QC_OFFICER') || canSignInpatient)"
        ref="qcPanelRef"
        :bed-info="qcBedInfo"
        :can-return="canQcReturnEmr"
        :can-open-board="true"
        @open="openQcRecord"
        @open-board="router.push('/qc')"
      />

      <div class="workbench-grid">
        <div class="main-column">
          <section class="section-card patient-card">
            <div class="patient-card-head">
              <div class="patient-card-title">
                <span class="eyebrow">我的患者</span>
                <h2>{{ patientSectionTitle }}</h2>
                <span class="count-pill calm-mono">
                  {{ filteredEncounters.length }} / {{ workbench.encounters.value.length }}
                </span>
              </div>
              <div class="patient-card-tools">
                <div class="status-segment" role="tablist" aria-label="按患者状态筛选">
                  <button
                    type="button"
                    :class="{ active: filterStatus === 'ALL' }"
                    @click="filterStatus = 'ALL'"
                  >全部</button>
                  <button
                    type="button"
                    :class="{ active: filterStatus === 'IN_HOSPITAL' }"
                    @click="filterStatus = 'IN_HOSPITAL'"
                  >在院</button>
                  <button
                    type="button"
                    :class="{ active: filterStatus === 'PRE_ADMISSION' }"
                    @click="filterStatus = 'PRE_ADMISSION'"
                  >预住院</button>
                </div>
                <el-input
                  v-model="keyword"
                  size="small"
                  clearable
                  placeholder="搜索住院号、患者编号、诊断、床号"
                  class="patient-search"
                />
              </div>
            </div>

            <div v-if="filteredEncounters.length === 0" class="patient-empty">
              <template v-if="hasActiveFilter">
                <strong>当前筛选无匹配患者</strong>
                <span>可调整状态或关键词重新查找</span>
                <el-button size="small" @click="clearFilters">清空筛选</el-button>
              </template>
              <template v-else>
                <strong>当前暂无在管住院患者</strong>
                <span>新入院申请审核通过后会出现在这里</span>
                <el-button
                  v-if="navAdmissions"
                  size="small"
                  type="primary"
                  @click="router.push('/admissions')"
                >
                  前往入院申请
                </el-button>
              </template>
            </div>

            <el-table
              v-else
              :data="filteredEncounters"
              row-key="encounterId"
              class="patient-table"
              @row-click="openRow"
            >
              <el-table-column label="患者与住院号" min-width="190">
                <template #default="{ row }">
                  <div class="cell-stack">
                    <span class="inpatient-no-line">
                      <strong class="calm-mono">{{ row.inpatientNo }}</strong>
                      <span
                        v-if="formatAdmissionType(row.admissionType)"
                        class="admission-type-badge"
                      >{{ formatAdmissionType(row.admissionType) }}</span>
                    </span>
                    <span class="cell-sub">{{ displayName(row.patientName) }} · 患者编号 {{ row.patientId }}</span>
                  </div>
                </template>
              </el-table-column>

              <el-table-column label="床位" min-width="132">
                <template #default="{ row }">
                  <div
                    class="cell-stack"
                    :title="resolveBed(row).isFallbackId ? resolveBed(row).rawBedId ?? '' : undefined"
                  >
                    <span class="bed-badge calm-mono">{{ resolveBed(row).bedLabel }}</span>
                    <span class="cell-sub">{{ resolveBed(row).wardLabel || '病区待定' }}</span>
                  </div>
                </template>
              </el-table-column>

              <el-table-column label="状态" width="100">
                <template #default="{ row }">
                  <el-tag
                    size="small"
                    :type="tagTypeOf(formatEncounterStatus(row.status).tone)"
                  >
                    {{ formatEncounterStatus(row.status).label }}
                  </el-tag>
                </template>
              </el-table-column>

              <el-table-column label="诊断" min-width="170">
                <template #default="{ row }">
                  <span class="ellipsis-text" :title="row.admissionDiagnosisName || '未填写诊断'">
                    {{ row.admissionDiagnosisName || '未填写诊断' }}
                  </span>
                </template>
              </el-table-column>

              <el-table-column label="诊疗团队" min-width="190">
                <template #default="{ row }">
                  <div class="cell-stack team-stack">
                    <span class="cell-sub team-line">责任医生 {{ row.attendingDoctorId ? nameWithId(row.attendingDoctorName, row.attendingDoctorId) : '未分配' }}</span>
                    <span class="cell-sub team-line">住院医师 {{ row.residentDoctorId ? nameWithId(row.residentDoctorName, row.residentDoctorId) : '未分配' }}</span>
                  </div>
                </template>
              </el-table-column>

              <el-table-column label="入院 / 预出院" width="160">
                <template #default="{ row }">
                  <div class="cell-stack">
                    <span class="calm-mono cell-mini">
                      {{ fmtDateTime(row.admissionTime) }}
                    </span>
                    <span class="cell-sub">预出院 {{ row.expectedDischargeDate || '—' }}</span>
                  </div>
                </template>
              </el-table-column>

              <el-table-column label="操作" width="236" fixed="right">
                <template #default="{ row }">
                  <div class="row-actions" @click.stop>
                    <el-button link type="primary" size="small" @click.stop="openRow(row)">详情</el-button>
                    <el-button v-if="navEmr" link type="primary" size="small" @click.stop="navigateWithEncounter(row, 'emr')">病历</el-button>
                    <el-button v-if="navOrders" link size="small" @click.stop="navigateWithEncounter(row, 'orders')">医嘱</el-button>
                    <el-button v-if="navDischarge" link size="small" @click.stop="navigateWithEncounter(row, 'discharge')">出院</el-button>
                  </div>
                </template>
              </el-table-column>
            </el-table>
          </section>
        </div>

        <aside class="side-column">
          <section class="section-card todo-card">
            <div class="side-card-head">
              <span class="eyebrow">临床待办</span>
              <h3>临床待办与快捷入口</h3>
            </div>
            <div class="todo-list">
              <button
                v-for="todo in todos"
                :key="todo.key"
                type="button"
                class="todo-row"
                :class="{ active: todo.count > 0 }"
                @click="handleTodoClick(todo.key)"
              >
                <span class="todo-main">
                  <strong>{{ todo.label }}</strong>
                  <small>{{ todo.hint }}</small>
                </span>
                <span class="todo-count calm-mono">{{ todo.count }}</span>
                <span class="todo-arrow" aria-hidden="true">→</span>
              </button>
            </div>
            <div v-if="quickModules.length" class="quick-chips">
              <el-button
                v-for="module in quickModules"
                :key="module.key"
                size="small"
                plain
                @click="router.push(module.path)"
              >
                {{ module.label }}
              </el-button>
            </div>
          </section>

          <WorkbenchDashboard
            :in-hospital="workbench.inHospitalCount.value"
            :pre-admission="workbench.preAdmissionCount.value"
            :pending-accept="workbench.pendingAcceptCount.value"
            :empty-beds="workbench.emptyBedCount.value"
            :encounters="workbench.encounters.value"
            :ward-beds="workbench.wardBeds.value"
            :can-open-beds="navBeds"
            @open-beds="router.push('/beds')"
          />
        </aside>
      </div>
    </div>

    <el-drawer v-model="drawerOpen" title="住院详情" size="620px">
      <template v-if="workbench.detail.value">
        <section class="detail-summary-card">
          <div class="detail-summary-head">
            <div>
              <span class="eyebrow">INPATIENT DETAIL</span>
              <h3 class="calm-mono">{{ workbench.detail.value.inpatientNo }}</h3>
            </div>
            <el-tag
              size="small"
              :type="tagTypeOf(formatEncounterStatus(workbench.detail.value.status).tone)"
            >{{ formatEncounterStatus(workbench.detail.value.status).label }}</el-tag>
          </div>
          <p class="detail-line">
            {{ displayName(workbench.detail.value.patientName) }} · 患者编号 {{ workbench.detail.value.patientId }} ·
            {{ detailBed?.bedLabel || '未分床' }}
            <template v-if="detailBed?.wardLabel"> · {{ detailBed.wardLabel }}</template>
            <template v-if="formatAdmissionType(workbench.detail.value.admissionType)">
              · {{ formatAdmissionType(workbench.detail.value.admissionType) }}
            </template>
          </p>
          <p class="detail-line">
            诊断 {{ workbench.summary.value?.currentDiagnosis?.join('、')
              || workbench.detail.value.admissionDiagnosisName || '—' }}
          </p>
          <div class="detail-quick-actions">
            <el-button v-if="navEmr" size="small" @click="navigateWithEncounter(workbench.detail.value, 'emr')">病历</el-button>
            <el-button v-if="navOrders" size="small" @click="navigateWithEncounter(workbench.detail.value, 'orders')">医嘱</el-button>
            <el-button v-if="navBeds" size="small" @click="router.push('/beds')">床位图</el-button>
          </div>
        </section>

        <el-tabs v-model="detailTab">
          <el-tab-pane label="诊疗时间轴" name="timeline">
            <div v-if="workbench.timeline.value.length" class="timeline-list">
              <div
                v-for="item in workbench.timeline.value"
                :key="item.eventId"
                class="timeline-row"
              >
                <span class="timeline-dot" aria-hidden="true"></span>
                <div>
                  <div class="timeline-title">{{ item.title }}</div>
                  <div class="timeline-meta calm-mono">{{ fmtDateTime(item.occurredAt) }}</div>
                  <div v-if="item.summary" class="timeline-summary">{{ item.summary }}</div>
                </div>
              </div>
            </div>
            <div v-else class="detail-empty">暂无诊疗时间轴记录</div>
          </el-tab-pane>

          <el-tab-pane label="床位与医生团队" name="team">
            <div class="detail-section-block">
              <h4>床位历史</h4>
              <div v-if="workbench.bedHistory.value.length" class="bed-history-list">
                <div
                  v-for="item in workbench.bedHistory.value"
                  :key="item.assignmentId"
                  class="bed-history-row"
                >
                  <span class="bed-badge calm-mono">
                    {{ formatBedDisplay(item.bedId, item.wardId, bedMap, wardMap).bedLabel }}
                  </span>
                  <span>{{ labelOf(item.assignmentType) }} · {{ labelOf(item.status) }}</span>
                </div>
              </div>
              <div v-else class="detail-empty">暂无床位变更记录</div>
            </div>

            <div class="detail-section-block">
              <h4>责任医生与住院医师</h4>
              <div v-if="workbench.doctorAssignments.value.length" class="doctor-list">
                <div
                  v-for="item in workbench.doctorAssignments.value"
                  :key="item.assignmentId"
                  class="doctor-row"
                >
                  <span>
                    <strong>{{ item.doctorName || '医生' }}</strong>
                    <small>{{ labelOf(item.role) }} · {{ item.status === 'PENDING' ? '待主任确认' : labelOf(item.status) }}</small>
                    <small v-if="item.rejectReason">拒接原因：{{ item.rejectReason }}</small>
                  </span>
                  <el-button
                    v-if="canAcceptDoctor && item.status === 'ACTIVE'"
                    link
                    type="primary"
                    size="small"
                    :loading="workbench.saving.value"
                    :disabled="workbench.saving.value"
                    @click="acceptDoctor(item.assignmentId, item.version)"
                  >接诊</el-button>
                  <el-button
                    v-if="canConfirmDoctor && item.status === 'PENDING'"
                    link
                    type="primary"
                    size="small"
                    :loading="workbench.saving.value"
                    :disabled="workbench.saving.value"
                    @click="confirmDoctor(item.assignmentId, item.version)"
                  >确认生效</el-button>
                  <el-button
                    v-if="canRejectDoctor && item.status === 'PENDING'"
                    link
                    type="danger"
                    size="small"
                    :loading="workbench.saving.value"
                    :disabled="workbench.saving.value"
                    @click="rejectDoctor(item.assignmentId, item.version)"
                  >拒接</el-button>
                </div>
              </div>
              <div v-else class="detail-empty">暂未分派医生团队</div>
            </div>

            <div v-if="workbench.recommendation.value" class="detail-section-block candidates">
              <h4>推荐医生</h4>
              <button
                v-for="candidate in workbench.recommendation.value.candidates"
                :key="candidate.doctorId"
                type="button"
                class="candidate"
                @click="pickCandidate(candidate)"
              >
                <strong>#{{ candidate.rank }} {{ candidate.doctorName || '医生' }}</strong>
                <span>在管 {{ candidate.activePatientCount ?? '—' }} · 评分 {{ candidate.score }}</span>
                <small>{{ candidate.reasons.join('；') }}</small>
              </button>
            </div>
          </el-tab-pane>

          <el-tab-pane label="住院流转操作" name="actions">
            <div class="actions">
              <template v-if="canAdmit">
                <h4>正式入院</h4>
                <el-select v-model="attendingDoctorId" filterable clearable placeholder="选择责任医生">
                  <el-option v-for="item in doctorOptions" :key="item.value" :label="item.label" :value="item.value" />
                </el-select>
                <el-select v-model="residentDoctorId" filterable clearable placeholder="选择住院医生">
                  <el-option v-for="item in doctorOptions" :key="item.value" :label="item.label" :value="item.value" />
                </el-select>
                <el-select v-model="careLevelId" filterable clearable placeholder="选择护理级别">
                  <el-option v-for="item in careLevels" :key="item.careLevelId" :label="item.levelName" :value="String(item.careLevelId)" />
                </el-select>
                <el-button
                  type="primary"
                  :loading="workbench.saving.value"
                  :disabled="workbench.saving.value"
                  @click="admit"
                >正式入院</el-button>
              </template>
              <template v-if="canTransferOrReissue">
                <h4>转床与重发</h4>
                <el-select v-model="transferBedId" filterable placeholder="选择目标空床">
                  <el-option v-for="item in availableBedOptions" :key="item.value" :label="item.label" :value="item.value" />
                </el-select>
                <p v-if="availableBedOptions.length === 0" class="hint">当前可见病区暂无空床</p>
                <el-input v-model="transferReason" placeholder="转床原因" />
                <el-button
                  :loading="workbench.saving.value"
                  :disabled="workbench.saving.value"
                  @click="transfer"
                >转床</el-button>
                <el-input v-model="reissueReason" placeholder="重发住院号原因" />
                <el-button
                  :loading="workbench.saving.value"
                  :disabled="workbench.saving.value"
                  @click="reissue"
                >重发住院号</el-button>
              </template>
              <template v-if="canRecommendDoctor || canAssignDoctor">
                <h4>医生团队</h4>
                <el-select v-model="assignDoctorId" filterable placeholder="选择医生（可先推荐）">
                  <el-option v-for="item in doctorOptions" :key="item.value" :label="item.label" :value="item.value" />
                </el-select>
                <el-select v-model="assignRole">
                  <el-option label="责任医生" value="ATTENDING" />
                  <el-option label="住院医生" value="RESIDENT" />
                </el-select>
              </template>
              <template v-if="canRecommendDoctor">
                <el-select v-model="specialtyCode" filterable clearable placeholder="专科（可空）">
                  <el-option v-for="item in SPECIALTY_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
                </el-select>
                <el-switch v-model="includeWorkload" active-text="纳入在管负荷" />
                <el-button
                  :loading="workbench.saving.value"
                  :disabled="workbench.saving.value"
                  @click="recommend"
                >推荐医生</el-button>
              </template>
              <el-button
                v-if="canAssignDoctor"
                type="primary"
                plain
                :loading="workbench.saving.value"
                :disabled="workbench.saving.value"
                @click="assignDoctor"
              >分派医生</el-button>
            </div>
          </el-tab-pane>
        </el-tabs>
      </template>
    </el-drawer>
  </AppShell>
</template>

<style scoped>
.workbench-page {
  display: grid;
  gap: 14px;
}

.summary-bar {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 14px;
  flex-wrap: wrap;
  padding: 14px 16px;
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  background: var(--surface);
  box-shadow: var(--shadow-sm);
}

.summary-left {
  display: grid;
  gap: 8px;
  min-width: 0;
}

.persona-focus { margin: 4px 0 0; color: var(--calm-muted, #6b7280); font-size: 13px; }
.summary-title-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}

.summary-title-row h1 {
  margin: 3px 0 0;
  font: 700 20px/1.2 var(--font-display);
}

.identity-pills,
.summary-meta,
.summary-actions,
.detail-quick-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.identity-pill,
.ward-badge {
  display: inline-flex;
  align-items: center;
  padding: 3px 9px;
  border-radius: 999px;
  background: var(--fg-soft);
  color: var(--muted);
  font-size: 11px;
}

.role-pill {
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
}

.ward-badge {
  background: var(--accent-light);
  color: var(--accent);
  border: 1px solid color-mix(in oklch, var(--accent) 26%, var(--border));
}

.meta-clock {
  color: var(--muted);
  font-size: 11px;
}

.critical-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 18px;
  height: 18px;
  margin-left: 4px;
  padding: 0 5px;
  border-radius: 999px;
  background: var(--danger);
  color: #fff;
  font-size: 10px;
  font-weight: 700;
}

.alert-banner {
  margin-bottom: 0;
  cursor: pointer;
}

.error-line {
  margin: 0;
  color: var(--danger);
  font-size: 12px;
}

.kpi-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
}

.kpi-card {
  display: grid;
  gap: 4px;
  padding: 13px 15px;
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  background: var(--surface);
  color: var(--fg);
  text-align: left;
  cursor: pointer;
  box-shadow: var(--shadow-sm);
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}

.kpi-card:hover:not(:disabled) {
  border-color: color-mix(in oklch, var(--accent) 35%, var(--border));
}

.kpi-card.active {
  border-color: var(--accent);
  background: var(--accent-light);
}

.kpi-card:disabled {
  cursor: default;
  opacity: 0.82;
}

.kpi-label {
  color: var(--muted);
  font-size: 11px;
  font-weight: 600;
}

.kpi-card strong {
  font-size: 26px;
  line-height: 1.1;
}

.kpi-card small {
  color: var(--muted);
  font-size: 10px;
}

.warning-text { color: var(--warning); }
.success-text { color: var(--success); }

.workbench-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.95fr) minmax(320px, 1fr);
  gap: 14px;
  align-items: start;
}

.main-column,
.side-column {
  min-width: 0;
  display: grid;
  gap: 12px;
}

.patient-card {
  margin-bottom: 0;
}

.patient-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  padding: 14px 18px;
  border-bottom: 1px solid var(--border);
}

.patient-card-title {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.patient-card-title h2 {
  margin: 0;
  font: 600 15px/1.2 var(--font-display);
}

.count-pill {
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 11px;
  font-weight: 600;
}

.patient-card-tools {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.status-segment {
  display: inline-flex;
  align-items: center;
  padding: 2px;
  border-radius: 8px;
  background: var(--fg-soft);
}

.status-segment button {
  padding: 4px 10px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--muted);
  font-size: 11px;
  cursor: pointer;
}

.status-segment button.active {
  background: var(--surface);
  color: var(--accent);
  font-weight: 600;
  box-shadow: var(--shadow-sm);
}

.patient-search {
  width: 220px;
}

.patient-table {
  width: 100%;
}

.cell-stack {
  display: grid;
  gap: 2px;
  min-width: 0;
}

.inpatient-no-line {
  display: flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
}

.inpatient-no-line strong {
  font-size: 12px;
}

.admission-type-badge {
  flex: 0 0 auto;
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 10px;
}

.team-line {
  white-space: normal;
  overflow: visible;
  text-overflow: clip;
  overflow-wrap: anywhere;
  line-height: 1.5;
}

.cell-sub {
  color: var(--muted);
  font-size: 10px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.cell-mini {
  font-size: 11px;
  white-space: nowrap;
}

.bed-badge {
  display: inline-flex;
  align-items: center;
  justify-self: start;
  max-width: 100%;
  padding: 2px 7px;
  border-radius: 6px;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 11px;
  font-weight: 600;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.ellipsis-text {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12px;
}

.row-actions {
  display: flex;
  align-items: center;
  flex-wrap: nowrap;
  gap: 2px;
}

.patient-empty {
  display: grid;
  justify-items: center;
  gap: 6px;
  padding: 34px 16px;
  color: var(--muted);
  font-size: 12px;
  text-align: center;
}

.patient-empty strong {
  color: var(--fg);
  font-size: 13px;
}

.side-card-head {
  padding: 14px 16px 10px;
  border-bottom: 1px solid var(--border);
}

.side-card-head h3 {
  margin: 3px 0 0;
  font: 600 14px/1.3 var(--font-display);
}

.todo-card {
  margin-bottom: 0;
  padding-bottom: 12px;
}

.todo-list {
  display: grid;
  gap: 6px;
  padding: 10px 12px 8px;
}

.todo-row {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  padding: 9px 10px;
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--surface);
  color: var(--fg);
  text-align: left;
  cursor: pointer;
}

.todo-row:hover {
  background: var(--accent-light);
}

.todo-row.active {
  border-color: color-mix(in oklch, var(--accent) 34%, var(--border));
}

.todo-main {
  display: grid;
  gap: 1px;
  flex: 1;
  min-width: 0;
}

.todo-main strong {
  font-size: 12px;
}

.todo-main small {
  color: var(--muted);
  font-size: 10px;
}

.todo-count {
  min-width: 24px;
  padding: 2px 7px;
  border-radius: 999px;
  background: var(--fg-soft);
  color: var(--muted);
  font-size: 11px;
  font-weight: 700;
  text-align: center;
}

.todo-row.active .todo-count {
  background: var(--accent-soft);
  color: var(--accent);
}

.todo-arrow {
  color: var(--muted);
  font-size: 12px;
}

.quick-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  padding: 4px 12px 0;
}

.detail-summary-card {
  padding: 12px 14px;
  margin-bottom: 12px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: color-mix(in oklch, var(--bg) 55%, var(--surface));
}

.detail-summary-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 6px;
}

.detail-summary-head h3 {
  margin: 3px 0 0;
  font: 700 17px/1.2 var(--font-display);
}

.detail-line {
  margin: 4px 0 0;
  color: var(--muted);
  font-size: 11px;
}

.detail-quick-actions {
  margin-top: 8px;
}

.timeline-list,
.bed-history-list,
.doctor-list {
  display: grid;
  gap: 8px;
}

.timeline-row {
  display: flex;
  gap: 10px;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--surface);
}

.timeline-dot {
  width: 8px;
  height: 8px;
  margin-top: 5px;
  flex: 0 0 auto;
  border-radius: 50%;
  background: var(--accent);
}

.timeline-title {
  font-size: 12px;
  font-weight: 600;
}

.timeline-meta {
  color: var(--muted);
  font-size: 10px;
}

.timeline-summary {
  margin-top: 2px;
  color: var(--muted);
  font-size: 11px;
}

.detail-section-block {
  display: grid;
  gap: 8px;
  margin-bottom: 14px;
}

.detail-section-block h4 {
  margin: 0;
  font-size: 12px;
}

.bed-history-row,
.doctor-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 7px 9px;
  border: 1px solid var(--border);
  border-radius: 8px;
  font-size: 11px;
}

.doctor-row > span {
  display: grid;
  gap: 1px;
}

.doctor-row small {
  color: var(--muted);
  font-size: 10px;
}

.detail-empty {
  padding: 14px 8px;
  color: var(--muted);
  font-size: 11px;
  text-align: center;
}

.actions,
.candidates {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.actions h4 {
  margin: 10px 0 2px;
  color: var(--muted);
  font-size: 11px;
}

.candidate {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 8px;
  text-align: left;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 8px;
  cursor: pointer;
}

.candidate small {
  color: var(--muted);
}

@media (max-width: 1180px) {
  .workbench-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 860px) {
  .kpi-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .patient-search {
    width: 100%;
  }
}
</style>
