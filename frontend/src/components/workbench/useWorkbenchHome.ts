import { computed, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useAuthStore } from '@/stores/auth'
import { useRolePermissions } from '@/composables/useRolePermissions'
import { useWorkbench } from '@/composables/useWorkbench'
import { useQualityControl } from '@/composables/useQualityControl'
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
} from './workbenchHelpers'
import { emptyWriteKey, resetWriteKey, stableWriteKey } from '@/utils/stableWriteKey'
import { DOCTOR_OPTIONS } from '@/utils/clinicalDictionaries'
import type { CareLevel } from '@/api/config'
import type { CriticalValueAlert } from '@/api/clinicalSafety'

export function useWorkbenchHomeState() {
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

  return {
    auth, router, workbench, formatAdmissionType, formatBedDisplay, formatEncounterStatus,
    formatRoleLabels, computeBedSummary, filterEncounters,
    canAdmit, canTransferOrReissue, canRecommendDoctor, canAssignDoctor, canAcceptDoctor,
    canQcReturnEmr, navAdmissions, navBeds, navOrders, navNursing, navEmr, navQc,
    navDischarge, navHandover, criticalAlerts, unackedCriticalList, resolvedAlertWardIds,
    criticalAlertsLoadFailed, qcForSign, canSignInpatient, pendingSignCount,
    filterStatus, keyword, detailTab, drawerOpen, qcPanelRef, attendingDoctorId,
    residentDoctorId, careLevelId, transferBedId, transferReason, reissueReason, careLevels,
    assignDoctorId, assignRole, specialtyCode, includeWorkload,
    roleLabels, primaryRoleLabel, workbenchTitle, rolePersona, greeting, patientSectionTitle,
    bedMap, wardMap, doctorOptions, availableBedOptions, visibleWardBadges, todayText,
    bedSummary, filteredEncounters, hasActiveFilter, todos, quickModules, detailBed,
    qcBedInfo, resolveBed, tagTypeOf, clearFilters, handleTodoClick, openRow, requireText,
    admit, transfer, reissue, recommend, pickCandidate, assignDoctor, canConfirmDoctor,
    canRejectDoctor, confirmDoctor, rejectDoctor, acceptDoctor,
  }
}
