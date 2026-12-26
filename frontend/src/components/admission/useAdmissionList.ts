import { computed, onMounted, reactive, ref } from 'vue'
import { displayName, fmtDateTime, labelOf, nameWithId, recommendationEngineLabel } from '@/utils/labels'
import { doctorTitleLabel } from '@/components/beds/transferRecommendation'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useAdmissions } from '@/composables/useAdmissions'
import { canCancelAdmissionStatus, useRolePermissions } from '@/composables/useRolePermissions'
import { useAuthStore } from '@/stores/auth'
import { consumePendingAiPrefill } from '@/stores/aiPrefill'
import { findTodayRegistrationByPatient, getOutpatientCallQueue } from '@/api/outpatientCall'
import { fetchWards, type Ward } from '@/api/config'
import { ApiError } from '@/api/client'
import type {
  AcceptApplicationBody,
  AdmissionApplication,
  AdmissionAcceptResult,
  BedCandidate,
  CreateAdmissionBody,
  DoctorCandidate,
  PlacementRecommendationRequest,
} from '@/api/admissions'
import { emptyWriteKey, resetWriteKey, stableWriteKey, type WriteKeyBag } from '@/utils/stableWriteKey'
import { admissionFlow, isDuplicateAdmissionMessage } from '@/utils/admissionFlow'

export function useAdmissionList() {
const STATUS_OPTIONS = ['', 'DRAFT', 'SUBMITTED', 'ACCEPTED', 'WAIT_BED', 'ADMITTED', 'REJECTED', 'CANCELLED']
const STATUS_LABELS: Record<string, string> = {
  DRAFT: '草稿', SUBMITTED: '已提交待接收', ACCEPTED: '已接收', WAIT_BED: '待床位',
  ADMITTED: '已入院', REJECTED: '已拒收', CANCELLED: '已取消',
}
const SOURCE_LABELS: Record<string, string> = {
  OUTPATIENT: '门诊', EMERGENCY: '急诊', INTERNAL: '院内转入', TRANSFER: '转院',
}
function flowOf(row: AdmissionApplication) {
  return admissionFlow(row)
}
function fmtTime(v?: string | null) {
  return fmtDateTime(v)
}
const router = useRouter()
const admissions = useAdmissions()
const auth = useAuthStore()
const { canCreateAdmission, canAcceptAdmission, canCancelAdmission } = useRolePermissions()
const keyword = ref('')
const status = ref('')
const page = ref(1)
const pageSize = ref(20)
const drawerOpen = ref(false)
const acceptOpen = ref(false)
const resultOpen = ref(false)
const activeId = ref('')
const activeApplication = ref<AdmissionApplication | null>(null)
const targetWardId = ref('')
const triageNote = ref('')
const selectedBedId = ref('')
const selectedDoctorId = ref('')
const selectedResidentDoctorId = ref('')
const accepted = ref<{
  inpatientNo: string
  encounterId: string
  wardId?: string | null
  bedId?: string | null
  bedLabel?: string
  doctorLabel?: string
  residentLabel?: string
} | null>(null)
const draftKey = reactive(emptyWriteKey())
const submitKey = reactive(emptyWriteKey())
const acceptKey = reactive(emptyWriteKey())
const recommendationKey = reactive(emptyWriteKey())
const rejectKey = reactive(emptyWriteKey())
const cancelKey = reactive(emptyWriteKey())
const recommendationNonce = ref(0)
const isHeadNurse = computed(() => auth.hasRole('HEAD_NURSE'))
const isChief = computed(() => auth.hasRole('CHIEF'))
const recommendation = computed(() => admissions.recommendation.value)
const recommendationLoading = computed(() => admissions.recommendationLoading.value)
const recommendationError = computed(() => admissions.recommendationError.value)
const bedCandidates = computed<BedCandidate[]>(() => recommendation.value?.bedCandidates ?? [])
const doctorCandidates = computed<DoctorCandidate[]>(() => recommendation.value?.doctorCandidates ?? [])
const selectedBed = computed(() => (
  bedCandidates.value.find((item) => item.bedId === selectedBedId.value) ?? null
))
const selectedDoctor = computed(() => (
  doctorCandidates.value.find((item) => item.doctorId === selectedDoctorId.value) ?? null
))
// 住院医师候选：优先后端 residentDoctorCandidates；旧响应无此字段时从医生候选中筛住院医师职称兜底
const residentDoctorCandidates = computed<DoctorCandidate[]>(() => {
  const fromApi = recommendation.value?.residentDoctorCandidates
  if (Array.isArray(fromApi) && fromApi.length) return fromApi
  return doctorCandidates.value.filter((item) => item.title === 'RESIDENT' || (item.title || '').includes('住院医师'))
})
const selectedResidentDoctor = computed(() => (
  residentDoctorCandidates.value.find((item) => item.doctorId === selectedResidentDoctorId.value) ?? null
))
function defaultResidentDoctorId(attendingDoctorId: string): string {
  return residentDoctorCandidates.value.find((item) => item.doctorId !== attendingDoctorId)?.doctorId ?? ''
}
function selectAttendingDoctor(doctorId: string) {
  selectedDoctorId.value = doctorId
  // 主治与住院医师不能为同一人：冲突时自动改选下一位本科室住院医师（无则清空，后端默认补齐）
  if (selectedResidentDoctorId.value === doctorId) {
    selectedResidentDoctorId.value = defaultResidentDoctorId(doctorId)
  }
}
const temporaryBedOptions = computed(() => recommendation.value?.temporaryBedOptions ?? null)
const bedFull = computed(() => Boolean(recommendation.value)
  && (Boolean(recommendation.value?.bedFull) || bedCandidates.value.length === 0))
const duplicateAdmissionError = computed(() => (
  isDuplicateAdmissionMessage(recommendationError.value) ? recommendationError.value : ''
))
const canConfirmAccept = computed(() => {
  if (!activeApplication.value || admissions.saving.value || recommendationLoading.value
    || duplicateAdmissionError.value) {
    return false
  }
  if (selectedBed.value) {
    return true
  }
  if (recommendationError.value || !recommendation.value) {
    return isHeadNurse.value
  }
  if (bedFull.value || !selectedBedId.value) {
    if (isHeadNurse.value) {
      return true
    }
    return Boolean(selectedDoctor.value)
  }
  return isHeadNurse.value
})
const acceptDisabledHint = computed(() => {
  if (duplicateAdmissionError.value) {
    return duplicateAdmissionError.value
  }
  if (recommendationLoading.value) {
    return '正在生成安置推荐，请稍候…'
  }
  if (isChief.value && !isHeadNurse.value && !selectedBed.value && !selectedDoctor.value
    && (bedFull.value || recommendationError.value || !recommendation.value)) {
    return '当前无可用床位且未选择医生：请先前往床位看板加床或选择医生后再确认接收。'
  }
  return ''
})

const SEVERITY_LABELS: Record<string, string> = { STABLE: '平稳', SERIOUS: '较重', CRITICAL: '危重' }
const INSURANCE_LABELS: Record<string, string> = {
  EMPLOYEE_MI: '职工医保', RESIDENT_MI: '居民医保', SELF_PAY: '自费', COMMERCIAL: '商业保险', CROSS_PROVINCE: '异地医保',
}
const PRIORITY_LABELS: Record<string, string> = { NORMAL: '普通', URGENT: '加急', EMERGENCY: '急诊' }
function severityText(value?: string | null) {
  if (!value) return '—'
  return SEVERITY_LABELS[value] || labelOf(value)
}
function insuranceText(value?: string | null) {
  if (!value) return '未知/未填写'
  return INSURANCE_LABELS[value] || labelOf(value)
}
function priorityText(value?: string | null) {
  if (!value) return '—'
  return PRIORITY_LABELS[value] || labelOf(value)
}
const DEPARTMENT_LABELS: Record<string, string> = { '1001': '心内科', '1002': '呼吸科', '1003': '检验科' }
function departmentLabel(departmentId?: string | null) {
  if (!departmentId) return '本科室'
  return DEPARTMENT_LABELS[departmentId] || '本科室'
}
function isolationText(row: AdmissionApplication) {
  if (!row.isolationRequired) return '不需要'
  // CONTACT/DROPLET/AIRBORNE 等英文码统一中文化，未知码兜底「需要隔离」
  const label = row.isolationType ? labelOf(row.isolationType) : ''
  return label && label !== '未知状态' && label !== '—' && label !== '无' ? label : '需要隔离'
}

const draft = reactive({
  patientId: '',
  sourceType: 'OUTPATIENT',
  sourceRegistrationId: '',
  targetDepartmentId: '',
  applicantDepartmentId: '',
  admissionReason: '',
  preliminaryDiagnosisName: '',
  priority: 'NORMAL',
  severity: 'STABLE',
  insuranceType: '',
  greenChannel: false,
  missingInfoFlag: false,
})

// 患者选择器：今日候诊队列（姓名+排队号）；急诊/转院无挂号时可录入患者编号
const queuePatientOptions = ref<Array<{ value: string; label: string; registrationId: string }>>([])
async function loadQueuePatients() {
  try {
    const queue = await getOutpatientCallQueue()
    const rows = [queue.currentCall, ...(queue.waiting ?? []), ...(queue.skipped ?? [])]
      .filter((row): row is NonNullable<typeof row> => Boolean(row))
    const map = new Map<string, { value: string; label: string; registrationId: string }>()
    for (const row of rows) {
      map.set(row.patientId, {
        value: row.patientId,
        label: `${row.patientName?.trim() || '患者'} · 排队号 #${row.queueNo ?? '—'}`,
        registrationId: row.registrationId,
      })
    }
    queuePatientOptions.value = [...map.values()]
  } catch { queuePatientOptions.value = [] }
}
function onPatientSelect(patientId: string) {
  const hit = queuePatientOptions.value.find((item) => item.value === patientId)
  if (hit && draft.sourceType === 'OUTPATIENT') draft.sourceRegistrationId = hit.registrationId
  void autoFillRegistration()
}
const wardOptions = ref<Ward[]>([])
async function loadWardOptions() {
  try { wardOptions.value = await fetchWards({ status: 'ACTIVE' }) } catch { wardOptions.value = [] }
}

async function autoFillRegistration() {
  // 门诊转入：按患者编号从今日门诊队列自动带入挂号单号
  if (draft.sourceType !== 'OUTPATIENT' || !draft.patientId.trim()) return
  try {
    const hit = await findTodayRegistrationByPatient(draft.patientId.trim())
    if (hit) {
      draft.sourceRegistrationId = String(hit.registrationId)
      ElMessage.success(`已自动带入门诊挂号单 ${hit.registrationId}`)
    }
  } catch { /* 队列不可用时保留手填 */ }
}

function openCreate() {
  // 申请科室 = 当前医生所在科室，自动带入不可改
  draft.applicantDepartmentId = auth.departmentId || draft.applicantDepartmentId || '1001'
  if (!draft.targetDepartmentId) draft.targetDepartmentId = draft.applicantDepartmentId
  void loadQueuePatients()
  drawerOpen.value = true
}

onMounted(() => {
  void reload()
  window.addEventListener('ai-prefill', consumeAiPrefill)
  consumeAiPrefill()
})

/** AI 助手跳转预填：打开新建申请并填入讨论内容，等医生确认。 */
function consumeAiPrefill() {
  const action = consumePendingAiPrefill((item) => item.payload?.form === 'admission-create')
  if (!action) return
  openCreate()
  if (action.payload.patientId) draft.patientId = action.payload.patientId
  if (action.payload.preliminaryDiagnosisName) draft.preliminaryDiagnosisName = action.payload.preliminaryDiagnosisName
  if (action.payload.admissionReason) draft.admissionReason = action.payload.admissionReason
  void autoFillRegistration()
  ElMessage.success('已填入 AI 整理内容，请确认后提交')
}

async function reload(resetPage = false) {
  if (resetPage) page.value = 1
  try {
    // 后端已按紧急度→提交时间排序分页，翻页可达全部申请，紧急申请恒在前列不被截断。
    await admissions.loadApplications({
      status: status.value || undefined,
      keyword: keyword.value || undefined,
      page: page.value,
      size: pageSize.value,
    })
  } catch {
    ElMessage.error(admissions.errorMessage.value || '申请列表加载失败')
  }
}

function onPageChange(nextPage: number) {
  page.value = nextPage
  void reload()
}

function resetDraft() {
  draft.patientId = ''
  draft.sourceType = 'OUTPATIENT'
  draft.sourceRegistrationId = ''
  draft.targetDepartmentId = ''
  draft.applicantDepartmentId = ''
  draft.admissionReason = ''
  draft.preliminaryDiagnosisName = ''
  draft.priority = 'NORMAL'
  draft.severity = 'STABLE'
  draft.insuranceType = ''
  draft.greenChannel = false
  draft.missingInfoFlag = false
}

function requireField(value: string, label: string, max = 500): string | null {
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

function showAdmissionError(fallback: string) {
  const message = admissions.errorMessage.value || fallback
  if (isDuplicateAdmissionMessage(message)) {
    void ElMessageBox.alert(message, '不能重复收住院', {
      type: 'error',
      confirmButtonText: '知道了',
    }).catch(() => undefined)
    return
  }
  ElMessage.error(message)
}

async function createDraft(submitAfter = false) {
  const patientId = requireField(draft.patientId, '患者', 32)
  const targetDepartmentId = requireField(draft.targetDepartmentId, '拟收治科室', 32)
  const applicantDepartmentId = requireField(draft.applicantDepartmentId, '申请科室', 32)
  const admissionReason = requireField(draft.admissionReason, '入院理由')
  if (!patientId || !targetDepartmentId || !applicantDepartmentId || !admissionReason) {
    return
  }
  const body: CreateAdmissionBody = {
    patientId,
    sourceType: draft.sourceType,
    targetDepartmentId,
    applicantDepartmentId,
    admissionReason,
    preliminaryDiagnosisName: draft.preliminaryDiagnosisName.trim() || undefined,
    priority: draft.priority,
    severity: draft.severity,
    insuranceType: draft.insuranceType || undefined,
  }
  if (draft.sourceType === 'OUTPATIENT') {
    body.sourceRegistrationId = draft.sourceRegistrationId.trim() || undefined
  } else {
    body.greenChannel = draft.greenChannel
    body.missingInfoFlag = draft.missingInfoFlag
  }
  const key = stableWriteKey(draftKey, body)
  try {
    const created = await admissions.createDraft(body, key)
    resetWriteKey(draftKey)
    drawerOpen.value = false
    resetDraft()
    if (submitAfter) {
      await admissions.submit(created, stableWriteKey(submitKey, { id: created.applicationId, version: created.version }))
      resetWriteKey(submitKey)
      ElMessage.success('申请已提交，等待护士长接收')
    } else {
      ElMessage.success('草稿已保存，可在列表点“提交申请”')
    }
  } catch {
    showAdmissionError('保存失败')
  }
}

async function submit(row: AdmissionApplication) {
  const key = stableWriteKey(submitKey, { id: row.applicationId, version: row.version })
  try {
    await admissions.submit(row, key)
    resetWriteKey(submitKey)
    ElMessage.success('申请已提交，等待护士长接收')
  } catch {
    showAdmissionError('提交失败')
  }
}

async function requestRecommendations(row: AdmissionApplication, forceNew = false) {
  if (forceNew) {
    recommendationNonce.value += 1
  }
  selectedBedId.value = ''
  selectedDoctorId.value = ''
  selectedResidentDoctorId.value = ''
  const body: PlacementRecommendationRequest = { includeWorkload: true }
  const key = stableWriteKey(recommendationKey, {
    id: row.applicationId,
    version: row.version,
    nonce: recommendationNonce.value,
  })
  try {
    const result = await admissions.loadPlacementRecommendations(row.applicationId, body, key)
    if (!result || activeId.value !== row.applicationId) {
      return
    }
    selectedBedId.value = result.bedCandidates?.[0]?.bedId ?? ''
    selectedDoctorId.value = result.doctorCandidates?.[0]?.doctorId ?? ''
    // 默认本科室住院医师首选（排除已选主治），接收表单可改选
    selectedResidentDoctorId.value = defaultResidentDoctorId(selectedDoctorId.value)
  } catch {
    // 推荐错误由 recommendationError 展示；保留弹窗与“重试/仅接收”分支
  }
}

function refreshRecommendations() {
  if (!activeApplication.value) {
    return
  }
  void requestRecommendations(activeApplication.value, true)
}

function openAccept(row: AdmissionApplication) {
  activeId.value = row.applicationId
  activeApplication.value = row
  targetWardId.value = ''
  triageNote.value = ''
  selectedBedId.value = ''
  selectedDoctorId.value = ''
  selectedResidentDoctorId.value = ''
  recommendationNonce.value = 0
  resetWriteKey(recommendationKey)
  admissions.resetRecommendation()
  acceptOpen.value = true
  void loadWardOptions()
  void requestRecommendations(row)
}

function onAcceptDialogClosed() {
  if (acceptOpen.value) {
    return
  }
  admissions.resetRecommendation()
  activeApplication.value = null
  selectedBedId.value = ''
  selectedDoctorId.value = ''
  selectedResidentDoctorId.value = ''
}

function buildAcceptPayload(forceOldOnly = false): AcceptApplicationBody {
  const payload: AcceptApplicationBody = {}
  const triage = triageNote.value.trim()
  if (triage) {
    payload.triageNote = triage
  }
  const bed = forceOldOnly ? null : selectedBed.value
  const doctor = selectedDoctor.value
  const resident = selectedResidentDoctor.value
  const rec = recommendation.value
  const applyResident = () => {
    if (resident && resident.doctorId !== doctor?.doctorId) {
      payload.residentDoctorId = resident.doctorId
      if (rec?.residentDoctorRecommendationId) {
        payload.residentDoctorRecommendationId = rec.residentDoctorRecommendationId
      }
    }
  }
  if (bed) {
    const ward = bed.wardId || targetWardId.value.trim()
    if (ward) {
      payload.targetWardId = ward
    }
    payload.preferredBedId = bed.bedId
    payload.reserveBed = true
    if (rec?.bedRecommendationId) {
      payload.bedRecommendationId = rec.bedRecommendationId
    }
    if (doctor) {
      payload.attendingDoctorId = doctor.doctorId
      if (rec?.doctorRecommendationId) {
        payload.doctorRecommendationId = rec.doctorRecommendationId
      }
    }
    applyResident()
    return payload
  }
  const ward = targetWardId.value.trim()
  if (ward) {
    payload.targetWardId = ward
  }
  if (doctor) {
    payload.attendingDoctorId = doctor.doctorId
    if (rec?.doctorRecommendationId) {
      payload.doctorRecommendationId = rec.doctorRecommendationId
    }
  }
  applyResident()
  return payload
}

async function confirmAccept(forceOldOnly = false) {
  const row = activeApplication.value
  if (!row) {
    return
  }
  if (admissions.saving.value || recommendationLoading.value) {
    return
  }
  if (!forceOldOnly && !canConfirmAccept.value) {
    return
  }
  const ward = targetWardId.value.trim()
  if (ward && !/^\d+$/.test(ward)) {
    ElMessage.warning('拟收治病区请填写数字编号，或留空稍后分床')
    return
  }
  const payload = buildAcceptPayload(forceOldOnly)
  const key = stableWriteKey(acceptKey, {
    id: row.applicationId,
    version: row.version,
    ...payload,
  })
  try {
    const result: AdmissionAcceptResult = await admissions.accept(row.applicationId, payload, key)
    resetWriteKey(acceptKey)
    const bed = forceOldOnly ? null : selectedBed.value
    const doctor = selectedDoctor.value
    const resident = selectedResidentDoctor.value
    const bedLabel = result.bedId
      ? `${result.wardId ?? bed?.wardId ?? ''} 病区 / ${bed?.roomNo ? `${bed.roomNo} 房 / ` : ''}${bed?.bedCode ?? result.bedId} 床`
      : ''
    const doctorLabel = result.attendingDoctorId
      ? (doctor ? `${doctor.doctorName}（${doctorTitleLabel(doctor.title)}）` : result.attendingDoctorId)
      : ''
    const residentLabel = result.residentDoctorId
      ? (resident && resident.doctorId === result.residentDoctorId
        ? `${resident.doctorName}（住院医师）`
        : '本科室住院医师')
      : ''
    accepted.value = {
      inpatientNo: result.inpatientNo,
      encounterId: result.encounterId,
      wardId: result.wardId ?? null,
      bedId: result.bedId ?? null,
      bedLabel,
      doctorLabel,
      residentLabel,
    }
    acceptOpen.value = false
    resultOpen.value = true
    admissions.resetRecommendation()
  } catch (error) {
    showAdmissionError('接收失败')
    const code = error instanceof ApiError ? error.code : null
    if (code === 50005 || code === 50006 || code === 50007) {
      // 409/推荐过期/床位并发冲突：保留当前申请上下文并刷新推荐，旧请求由 composable 序号丢弃
      if (activeId.value === row.applicationId) {
        await requestRecommendations(row, true)
      }
    }
  }
}

function goBeds() {
  if (!accepted.value) {
    return
  }
  resultOpen.value = false
  void router.push({ path: '/beds', query: { encounterId: accepted.value.encounterId } })
}

function goEmr() {
  if (!accepted.value) {
    return
  }
  resultOpen.value = false
  void router.push({ path: '/emr', query: { encounterId: accepted.value.encounterId } })
}

function goBedBoard() {
  acceptOpen.value = false
  void router.push('/beds')
}

async function askReason(title: string, bag: WriteKeyBag, row: AdmissionApplication): Promise<string | null> {
  try {
    const result = await ElMessageBox.prompt(`请填写${title}`, title, {
      inputPattern: /\S+/,
      inputErrorMessage: '原因不能为空',
    })
    const reason = result.value.trim()
    if (reason.length > 500) {
      ElMessage.warning(`${title}不能超过 500 字`)
      return null
    }
    return stableWriteKey(bag, { id: row.applicationId, version: row.version, reason })
      ? reason
      : null
  } catch (error) {
    if (error === 'cancel' || error === 'close') {
      return null
    }
    throw error
  }
}

async function reject(row: AdmissionApplication) {
  const reason = await askReason('拒收原因', rejectKey, row)
  if (!reason) {
    return
  }
  const key = stableWriteKey(rejectKey, { id: row.applicationId, version: row.version, reason })
  try {
    await admissions.reject(row.applicationId, reason, row.version, key)
    resetWriteKey(rejectKey)
    ElMessage.success('已拒收')
  } catch {
    ElMessage.error(admissions.errorMessage.value || '拒收失败')
  }
}

async function cancel(row: AdmissionApplication) {
  const reason = await askReason('取消原因', cancelKey, row)
  if (!reason) {
    return
  }
  const key = stableWriteKey(cancelKey, { id: row.applicationId, version: row.version, reason })
  try {
    await admissions.cancel(row.applicationId, reason, row.version, key)
    resetWriteKey(cancelKey)
    ElMessage.success('已取消')
  } catch {
    ElMessage.error(admissions.errorMessage.value || '取消失败')
  }
}

  return {
    STATUS_OPTIONS,
    STATUS_LABELS,
    SOURCE_LABELS,
    flowOf,
    fmtTime,
    router,
    admissions,
    auth,
    canCreateAdmission,
    canAcceptAdmission,
    canCancelAdmission,
    keyword,
    status,
    page,
    pageSize,
    drawerOpen,
    acceptOpen,
    resultOpen,
    activeId,
    activeApplication,
    targetWardId,
    triageNote,
    selectedBedId,
    selectedDoctorId,
    selectedResidentDoctorId,
    accepted,
    draftKey,
    submitKey,
    acceptKey,
    recommendationKey,
    rejectKey,
    cancelKey,
    recommendationNonce,
    isHeadNurse,
    isChief,
    recommendation,
    recommendationLoading,
    recommendationError,
    bedCandidates,
    doctorCandidates,
    selectedBed,
    selectedDoctor,
    residentDoctorCandidates,
    selectedResidentDoctor,
    defaultResidentDoctorId,
    selectAttendingDoctor,
    temporaryBedOptions,
    bedFull,
    duplicateAdmissionError,
    canConfirmAccept,
    acceptDisabledHint,
    SEVERITY_LABELS,
    INSURANCE_LABELS,
    PRIORITY_LABELS,
    severityText,
    insuranceText,
    priorityText,
    DEPARTMENT_LABELS,
    departmentLabel,
    isolationText,
    draft,
    queuePatientOptions,
    loadQueuePatients,
    onPatientSelect,
    wardOptions,
    loadWardOptions,
    autoFillRegistration,
    openCreate,
    consumeAiPrefill,
    reload,
    onPageChange,
    resetDraft,
    requireField,
    showAdmissionError,
    createDraft,
    submit,
    requestRecommendations,
    refreshRecommendations,
    openAccept,
    onAcceptDialogClosed,
    buildAcceptPayload,
    confirmAccept,
    goBeds,
    goEmr,
    goBedBoard,
    askReason,
    reject,
    cancel,
  }
}

export type AdmissionListCtx = ReturnType<typeof useAdmissionList>
