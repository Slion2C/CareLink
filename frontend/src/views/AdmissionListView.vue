<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { displayName, fmtDateTime, labelOf, nameWithId, recommendationEngineLabel } from '@/utils/labels'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppShell from '@/components/AppShell.vue'
import { useAdmissions } from '@/composables/useAdmissions'
import { canCancelAdmissionStatus, useRolePermissions } from '@/composables/useRolePermissions'
import { useAuthStore } from '@/stores/auth'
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
  EMPLOYEE_MI: '职工医保', RESIDENT_MI: '居民医保', SELF_PAY: '自费', COMMERCIAL: '商业保险', CROSS_PROVINCE: '跨省医保',
}
const PRIORITY_LABELS: Record<string, string> = { NORMAL: '普通', URGENT: '加急', EMERGENCY: '急诊' }
function severityText(value?: string | null) {
  if (!value) return '—'
  return SEVERITY_LABELS[value] || value
}
function insuranceText(value?: string | null) {
  if (!value) return '未知/未填写'
  return INSURANCE_LABELS[value] || value
}
function priorityText(value?: string | null) {
  if (!value) return '—'
  return PRIORITY_LABELS[value] || value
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
  const raw = sessionStorage.getItem('ai-pending-prefill')
  if (!raw) return
  try {
    const action = JSON.parse(raw)
    if (action?.payload?.form !== 'admission-create') return
    sessionStorage.removeItem('ai-pending-prefill')
    openCreate()
    if (action.payload.patientId) draft.patientId = action.payload.patientId
    if (action.payload.preliminaryDiagnosisName) draft.preliminaryDiagnosisName = action.payload.preliminaryDiagnosisName
    if (action.payload.admissionReason) draft.admissionReason = action.payload.admissionReason
    void autoFillRegistration()
    ElMessage.success('已填入 AI 整理内容，请确认后提交')
  } catch { /* 预填解析失败忽略 */ }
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
      ? (doctor ? `${doctor.doctorName}（${doctor.title || '医生'}）` : result.attendingDoctorId)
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
</script>

<template>
  <AppShell title="入院申请与接收">
    <section class="section-card admission__context">
      <div class="admission__context-body">
        <div class="admission__context-main">
          <span class="eyebrow">ADMISSION INTAKE</span>
          <p class="scope-hint">
            {{ canAcceptAdmission
              ? (isHeadNurse
                ? '护士长：接收/拒收已提交申请，可按推荐预留床位并指派医生；无床位时可仅接收稍后分床。'
                : '主任医师：可按安置推荐确认接收（含超限临时加床二次审批）；拒收由护士长操作。')
              : '医生：新建并提交入院申请；接收与分床由护士长完成。' }}
          </p>
          <span class="admission__count calm-mono">共 {{ admissions.total.value }} 条申请</span>
        </div>
        <div class="toolbar">
          <el-input v-model="keyword" placeholder="申请号 / 诊断 / 理由" clearable @keyup.enter="reload(true)" />
          <el-button @click="reload(true)">搜索</el-button>
          <el-button v-if="canCreateAdmission" type="primary" @click="openCreate">新建申请</el-button>
        </div>
      </div>
    </section>
    <p v-if="admissions.errorMessage.value" class="error">{{ admissions.errorMessage.value }}</p>
    <section class="section-card admission__queue">
      <div class="section-title">
        <span>入院申请队列</span>
        <span class="calm-mono admission__badge">{{ admissions.total.value }}</span>
      </div>
    <el-table v-loading="admissions.loading.value" :data="admissions.applications.value" row-key="applicationId">
      <el-table-column type="expand">
        <template #default="{ row }">
          <div class="detail">
            <el-steps :active="flowOf(row).active" finish-status="success" align-center>
              <el-step
                v-for="step in flowOf(row).steps"
                :key="step.title"
                :title="step.title"
                :description="fmtTime(step.time)"
                :status="step.status"
              />
            </el-steps>
            <el-alert
              v-if="row.status === 'REJECTED'"
              type="error" show-icon :closable="false"
              :title="`已被拒收：${row.rejectReason || '未填写原因'}`"
            />
            <el-alert
              v-else-if="row.status === 'CANCELLED'"
              type="info" show-icon :closable="false"
              :title="`已取消：${row.cancelReason || '未填写原因'}`"
            />
            <el-descriptions :column="3" border size="small">
              <el-descriptions-item label="申请号">{{ row.applyNo }}</el-descriptions-item>
              <el-descriptions-item label="初步诊断">{{ row.preliminaryDiagnosisName || '—' }}</el-descriptions-item>
              <el-descriptions-item label="申请医生">{{ nameWithId(row.applicantDoctorName, row.applicantDoctorId) }}</el-descriptions-item>
              <el-descriptions-item label="入院理由" :span="3">{{ row.admissionReason }}</el-descriptions-item>
              <el-descriptions-item label="隔离">{{ isolationText(row) }}</el-descriptions-item>
              <el-descriptions-item label="绿色通道">{{ row.greenChannel ? '是' : '否' }}</el-descriptions-item>
              <el-descriptions-item label="更新时间">{{ fmtTime(row.updatedAt) }}</el-descriptions-item>
            </el-descriptions>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="患者" min-width="150">
        <template #default="{ row }">
          <div class="cell-stack">
            <span>{{ displayName(row.patientName) }}</span>
            <span class="hint">患者编号 {{ row.patientId }}</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="applyNo" label="申请号" min-width="160" />
      <el-table-column label="来源" width="120">
        <template #default="{ row }">{{ SOURCE_LABELS[row.sourceType] || labelOf(row.sourceType) }}</template>
      </el-table-column>
      <el-table-column prop="status" label="状态" width="120">
        <template #default="{ row }">
          <el-tag :type="row.status === 'ADMITTED' ? 'success' : row.status === 'SUBMITTED' ? 'warning' : row.status === 'REJECTED' || row.status === 'CANCELLED' ? 'danger' : 'info'">{{ STATUS_LABELS[row.status] || labelOf(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="admissionReason" label="入院理由" min-width="180" />
      <el-table-column label="操作" width="280">
        <template #default="{ row }">
          <el-button
            v-if="row.status === 'DRAFT' && canCreateAdmission"
            link
            type="primary"
            :loading="admissions.saving.value"
            :disabled="admissions.saving.value"
            @click="submit(row)"
          >提交申请</el-button>
          <el-button
            v-if="row.status === 'SUBMITTED' && canAcceptAdmission"
            link
            type="primary"
            :disabled="admissions.saving.value"
            @click="openAccept(row)"
          >接收</el-button>
          <el-button
            v-if="row.status === 'SUBMITTED' && isHeadNurse"
            link
            :loading="admissions.saving.value"
            :disabled="admissions.saving.value"
            @click="reject(row)"
          >拒收</el-button>
          <el-button
            v-if="canCancelAdmission && canCancelAdmissionStatus(row.status)"
            link
            type="danger"
            :loading="admissions.saving.value"
            :disabled="admissions.saving.value"
            @click="cancel(row)"
          >取消</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-pagination
      v-if="admissions.total.value > pageSize"
      class="admission__pagination"
      layout="total, prev, pager, next"
      :total="admissions.total.value"
      :page-size="pageSize"
      :current-page="page"
      @current-change="onPageChange"
    />
    </section>

    <el-dialog v-model="drawerOpen" title="新建入院申请" width="720px" align-center>
      <el-form label-position="top" class="create-form">
        <el-form-item label="患者" required>
          <el-select
            v-model="draft.patientId"
            filterable
            allow-create
            default-first-option
            placeholder="从今日候诊队列选择患者（急诊可录入编号）"
            style="width: 100%"
            @change="onPatientSelect"
          >
            <el-option v-for="item in queuePatientOptions" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="来源">
          <el-select v-model="draft.sourceType">
            <el-option label="门诊" value="OUTPATIENT" />
            <el-option label="急诊" value="EMERGENCY" />
            <el-option label="院内转入" value="INTERNAL" />
            <el-option label="转院" value="TRANSFER" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="draft.sourceType === 'OUTPATIENT'" label="门诊挂号单号（自动带入）">
          <el-input v-model="draft.sourceRegistrationId" placeholder="选择患者后自动带入" disabled />
        </el-form-item>
        <template v-else>
          <el-form-item label="绿通"><el-switch v-model="draft.greenChannel" /></el-form-item>
          <el-form-item label="资料待补"><el-switch v-model="draft.missingInfoFlag" /></el-form-item>
        </template>
        <el-form-item label="拟收治科室" required>
          <el-select v-model="draft.targetDepartmentId">
            <el-option
              v-if="draft.targetDepartmentId && !['1001', '1002', '1003'].includes(draft.targetDepartmentId)"
              :label="draft.targetDepartmentId === draft.applicantDepartmentId ? '本科室' : '拟收治科室'"
              :value="draft.targetDepartmentId"
              disabled
            />
            <el-option label="心内科" value="1001" />
            <el-option label="呼吸科" value="1002" />
            <el-option label="检验科" value="1003" />
          </el-select>
        </el-form-item>
        <el-form-item label="申请科室（自动）"><el-input :model-value="departmentLabel(draft.applicantDepartmentId)" disabled /></el-form-item>
        <el-form-item label="入院理由" required class="full"><el-input v-model="draft.admissionReason" type="textarea" :rows="3" placeholder="症状、病程、为什么需要住院治疗" /></el-form-item>
        <el-form-item label="初步诊断"><el-input v-model="draft.preliminaryDiagnosisName" placeholder="如 社区获得性肺炎" /></el-form-item>
        <el-form-item label="医保类型">
          <el-select v-model="draft.insuranceType" clearable placeholder="未知请留空">
            <el-option label="职工医保" value="EMPLOYEE_MI" />
            <el-option label="居民医保" value="RESIDENT_MI" />
            <el-option label="自费" value="SELF_PAY" />
            <el-option label="商业保险" value="COMMERCIAL" />
            <el-option label="跨省" value="CROSS_PROVINCE" />
          </el-select>
          <p class="hint">医保未知时留空，不要默认成自费。</p>
        </el-form-item>
        <div class="form-actions">
          <el-button
            :loading="admissions.saving.value"
            :disabled="admissions.saving.value"
            @click="createDraft(false)"
          >保存草稿</el-button>
          <el-button
            type="primary"
            :loading="admissions.saving.value"
            :disabled="admissions.saving.value"
            @click="createDraft(true)"
          >保存并提交申请</el-button>
        </div>
      </el-form>
    </el-dialog>

    <el-dialog v-model="acceptOpen" title="接收入院申请" width="780px" @closed="onAcceptDialogClosed">
      <div v-if="activeApplication" class="accept-body">
        <el-descriptions title="申请摘要" :column="2" border size="small">
          <el-descriptions-item label="患者">{{ nameWithId(activeApplication.patientName, activeApplication.patientId) }}</el-descriptions-item>
          <el-descriptions-item label="申请号">{{ activeApplication.applyNo }}</el-descriptions-item>
          <el-descriptions-item label="初步诊断">{{ activeApplication.preliminaryDiagnosisName || '—' }}</el-descriptions-item>
          <el-descriptions-item label="严重度">{{ severityText(activeApplication.severity) }}</el-descriptions-item>
          <el-descriptions-item label="医保类型">{{ insuranceText(activeApplication.insuranceType) }}</el-descriptions-item>
          <el-descriptions-item label="优先级">{{ priorityText(activeApplication.priority) }}</el-descriptions-item>
          <el-descriptions-item label="护理级别">{{ activeApplication.expectedCareLevelId ? nameWithId(activeApplication.expectedCareLevelName, activeApplication.expectedCareLevelId, '名称未记录') : '未指定' }}</el-descriptions-item>
          <el-descriptions-item label="隔离要求">{{ isolationText(activeApplication) }}</el-descriptions-item>
          <el-descriptions-item label="房型偏好">{{ activeApplication.preferredRoomTypeId ? nameWithId(activeApplication.preferredRoomTypeName, activeApplication.preferredRoomTypeId, '名称未记录') : '未指定' }}</el-descriptions-item>
          <el-descriptions-item label="拟收治科室">{{ nameWithId(activeApplication.targetDepartmentName, activeApplication.targetDepartmentId, '名称未记录') }}</el-descriptions-item>
          <el-descriptions-item label="入院理由" :span="2">{{ activeApplication.admissionReason || '—' }}</el-descriptions-item>
        </el-descriptions>

        <div class="recommend-section">
          <div class="recommend-head">
            <h4>安置推荐</h4>
            <el-button
              size="small"
              :loading="recommendationLoading"
              :disabled="recommendationLoading || admissions.saving.value"
              @click="refreshRecommendations"
            >刷新推荐</el-button>
          </div>
          <p v-if="recommendationLoading" class="hint">正在生成床位/医生推荐，请稍候…</p>
          <el-alert
            v-if="recommendationError"
            type="error"
            show-icon
            :closable="false"
            :title="duplicateAdmissionError || `推荐加载失败：${recommendationError}`"
          >
            <template #default>
              <el-button size="small" :loading="recommendationLoading" @click="refreshRecommendations">重试</el-button>
              <span v-if="isHeadNurse && !duplicateAdmissionError" class="hint"> 也可使用下方“仅接收，稍后分床”继续。</span>
            </template>
          </el-alert>
        </div>

        <template v-if="recommendation">
          <div class="recommend-head">
            <h4>推荐床位</h4>
            <span class="hint">排序来源 {{ recommendationEngineLabel(recommendation.engine) }} · 有效期至 {{ fmtTime(recommendation.expiresAt) }}</span>
          </div>
          <div v-if="bedCandidates.length" class="candidate-list">
            <button
              v-for="bed in bedCandidates"
              :key="bed.bedId"
              type="button"
              class="candidate-card bed-card"
              :class="{ active: selectedBedId === bed.bedId }"
              @click="selectedBedId = bed.bedId"
            >
              <span class="candidate-rank">#{{ bed.rank }}</span>
              <span class="candidate-main">
                <strong>{{ bed.wardName || '病区名称未记录' }} · {{ bed.roomNo }} 房 · {{ bed.bedCode }} 床</strong>
                <span class="candidate-meta">
                  {{ bed.roomType ? labelOf(bed.roomType) : '标准房型' }} · 预估日费 {{ bed.estimatedDailyFee != null ? `¥${Number(bed.estimatedDailyFee).toFixed(2)}` : '—' }} · 评分 {{ bed.score }}
                </span>
                <span class="candidate-reasons">{{ (bed.reasons || []).join('；') }}</span>
              </span>
            </button>
          </div>
          <el-alert v-else type="warning" show-icon :closable="false" title="本科室暂无可用床位">
            <template #default>
              <p class="hint">可前往床位看板创建临时加床，或使用“仅接收，稍后分床 / 仅指派医生”继续。</p>
              <p v-if="temporaryBedOptions?.allowed" class="hint">
                {{ temporaryBedOptions.overLimitRequiresChief
                  ? '临时加床已达/将超上限：需由主任医师审批并确认接收。'
                  : '允许临时加床：护士长可直接操作，超上限时需主任医师确认接收。' }}
              </p>
              <p v-else class="hint">当前科室病区暂无可用病房，无法新增临时加床，请联系管理员。</p>
              <el-button size="small" @click="goBedBoard">前往床位看板</el-button>
              <el-button size="small" :loading="recommendationLoading" @click="refreshRecommendations">刷新推荐</el-button>
            </template>
          </el-alert>

          <div class="recommend-head doctor-head">
            <h4>推荐医生</h4>
            <el-button v-if="selectedDoctorId" size="small" link type="primary" @click="selectedDoctorId = ''">清空选择</el-button>
          </div>
          <div v-if="doctorCandidates.length" class="candidate-list">
            <button
              v-for="doctor in doctorCandidates"
              :key="doctor.doctorId"
              type="button"
              class="candidate-card doctor-card"
              :class="{ active: selectedDoctorId === doctor.doctorId }"
              @click="selectAttendingDoctor(doctor.doctorId)"
            >
              <span class="candidate-rank">#{{ doctor.rank }}</span>
              <span class="candidate-main">
                <strong>{{ doctor.doctorName }} · {{ doctor.title || '医生' }}</strong>
                <span class="candidate-meta">
                  专科匹配：{{ (doctor.specialtyMatch || []).join('、') || '—' }} · 在管患者 {{ doctor.activePatientCount ?? '—' }} · 评分 {{ doctor.score }}
                </span>
                <span class="candidate-reasons">{{ (doctor.reasons || []).join('；') }}</span>
              </span>
            </button>
          </div>
          <p v-else class="hint">暂无推荐医生；可不指定医生直接接收，或稍后处理医生分配。</p>

          <div class="recommend-head doctor-head">
            <h4>住院医师</h4>
            <span class="hint">默认本科室住院医师首选，可改选；分床接收时同时指派</span>
          </div>
          <div v-if="residentDoctorCandidates.length" class="candidate-list">
            <button
              v-for="doctor in residentDoctorCandidates"
              :key="`resident-${doctor.doctorId}`"
              type="button"
              class="candidate-card resident-card"
              :class="{ active: selectedResidentDoctorId === doctor.doctorId }"
              :disabled="doctor.doctorId === selectedDoctorId"
              @click="selectedResidentDoctorId = doctor.doctorId"
            >
              <span class="candidate-rank">#{{ doctor.rank }}</span>
              <span class="candidate-main">
                <strong>{{ doctor.doctorName }} · 住院医师</strong>
                <span class="candidate-meta">
                  专科匹配：{{ (doctor.specialtyMatch || []).join('、') || '—' }} · 在管患者 {{ doctor.activePatientCount ?? '—' }} · 评分 {{ doctor.score }}
                  <template v-if="doctor.doctorId === selectedDoctorId"> · 已选为主治，不能兼任</template>
                </span>
                <span class="candidate-reasons">{{ (doctor.reasons || []).join('；') }}</span>
              </span>
            </button>
          </div>
          <p v-else class="hint">本科室暂无住院医师候选；接收后可稍后指派住院医师。</p>
        </template>

        <div class="accept-manual">
          <div>
            <label class="hint">拟收治病区（可选）</label>
            <el-select v-model="targetWardId" clearable filterable placeholder="无床位时可稍后分床" style="width: 100%">
              <el-option
                v-for="ward in wardOptions"
                :key="ward.wardId"
                :label="`${ward.wardName}（${ward.wardCode}）`"
                :value="String(ward.wardId)"
              />
            </el-select>
          </div>
          <div>
            <label class="hint">接收备注</label>
            <el-input v-model="triageNote" placeholder="可选，如：按推荐收治" />
          </div>
        </div>
        <p v-if="acceptDisabledHint" class="hint warning-text">{{ acceptDisabledHint }}</p>
      </div>
      <template #footer>
        <el-button @click="acceptOpen = false">取消</el-button>
        <el-button
          v-if="isHeadNurse"
          :loading="admissions.saving.value"
          :disabled="admissions.saving.value || recommendationLoading || !activeApplication || Boolean(duplicateAdmissionError)"
          @click="confirmAccept(true)"
        >仅接收，稍后分床</el-button>
        <el-button
          type="primary"
          :loading="admissions.saving.value"
          :disabled="!canConfirmAccept || admissions.saving.value"
          @click="confirmAccept(false)"
        >确认接收</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="resultOpen" title="已生成住院号" width="460px">
      <div class="result-summary">
        <div class="result-summary__row">
          <span class="result-summary__label">住院号</span>
          <span class="result-summary__value calm-mono">{{ accepted?.inpatientNo }}</span>
        </div>
        <div v-if="accepted?.bedLabel" class="result-summary__row">
          <span class="result-summary__label">已预约床位</span>
          <span class="result-summary__value">{{ accepted.bedLabel }}</span>
        </div>
        <div v-if="accepted?.doctorLabel" class="result-summary__row">
          <span class="result-summary__label">已指派医生</span>
          <span class="result-summary__value">{{ accepted.doctorLabel }}</span>
        </div>
        <div v-if="accepted?.residentLabel" class="result-summary__row">
          <span class="result-summary__label">已指派住院医师</span>
          <span class="result-summary__value">{{ accepted.residentLabel }}</span>
        </div>
      </div>
      <template #footer>
        <el-button @click="resultOpen = false">关闭</el-button>
        <el-button @click="goEmr">查看病历</el-button>
        <el-button type="primary" @click="goBeds">去床位看板</el-button>
      </template>
    </el-dialog>
  </AppShell>
</template>

<style scoped>
.admission__context-body {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px 20px;
  padding: 16px 20px;
}

.admission__context-main {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
  min-width: 0;
  flex: 1 1 320px;
}

.admission__count,
.admission__badge {
  display: inline-flex;
  align-items: center;
  padding: 2px 10px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 12px;
  font-weight: 600;
  white-space: nowrap;
}

.section-title {
  justify-content: space-between;
}

.admission__queue :deep(.el-table) {
  border-radius: 0;
}

.admission__pagination {
  justify-content: flex-end;
  padding: 12px 4px 4px;
}

.toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin: 0;
}

.toolbar .el-input {
  width: 220px;
}

.toolbar :deep(.el-input__wrapper),
.toolbar :deep(.el-button) {
  border-radius: var(--radius-md);
}

.toolbar :deep(.el-button:focus-visible),
.form-actions :deep(.el-button:focus-visible),
.admission__queue :deep(.el-button:focus-visible),
:deep(.el-dialog .el-button:focus-visible) {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

.create-form {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  column-gap: 20px;
  row-gap: 2px;
}

.create-form .full,
.create-form .form-actions {
  grid-column: 1 / -1;
}

.create-form :deep(.el-form-item__content) {
  min-width: 0;
}

.create-form :deep(.el-input),
.create-form :deep(.el-select),
.create-form :deep(.el-textarea) {
  width: 100%;
}

.form-actions {
  display: flex;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 12px;
  margin-top: 8px;
}

.detail {
  display: grid;
  gap: 14px;
  padding: 16px 20px;
  background: var(--surface-subtle, var(--bg));
  border-radius: var(--radius-md);
}

.detail :deep(.el-descriptions) {
  border-radius: var(--radius-md);
  overflow: hidden;
  background: var(--surface);
}

.cell-stack {
  display: grid;
  gap: 2px;
}

.scope-hint {
  color: var(--muted);
  font-size: 13px;
  line-height: 1.55;
  margin: 0;
}

.hint,
.error {
  margin: 6px 0 0;
  font-size: 12px;
  color: var(--muted);
}

.error {
  color: var(--danger);
  margin: 0 0 12px;
}

.accept-body {
  display: grid;
  gap: 16px;
  min-width: 0;
}

.recommend-section {
  display: grid;
  gap: 8px;
}

.recommend-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 6px 10px;
}

.recommend-head h4 {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--fg);
}

.doctor-head {
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px dashed var(--border);
}

.candidate-list {
  display: grid;
  gap: 8px;
}

.candidate-card {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  width: 100%;
  padding: 12px 14px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface);
  color: var(--fg);
  text-align: left;
  cursor: pointer;
  transition:
    border-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    background-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    box-shadow var(--duration-fast, 140ms) var(--ease-out, ease-out),
    transform var(--duration-fast, 140ms) var(--ease-out, ease-out);
}

.candidate-card:hover:not(:disabled) {
  border-color: var(--accent);
  box-shadow: var(--shadow-sm);
  transform: translateY(-1px);
}

.candidate-card:active:not(:disabled) {
  transform: translateY(0.5px);
}

.candidate-card:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

.candidate-card.active {
  border-color: var(--accent);
  background: var(--accent-soft);
}

.candidate-card:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.candidate-rank {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 28px;
  height: 22px;
  padding: 0 6px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent);
  font-family: var(--font-mono);
  font-variant-numeric: tabular-nums;
  font-weight: 700;
  font-size: 12px;
  line-height: 1;
}

.candidate-card.active .candidate-rank {
  background: var(--accent);
  color: var(--surface);
}

.candidate-main {
  display: grid;
  gap: 5px;
  min-width: 0;
}

.candidate-main strong {
  font-size: 13px;
  font-weight: 600;
  line-height: 1.4;
}

.candidate-meta {
  color: var(--muted);
  font-size: 12px;
  line-height: 1.5;
  padding-bottom: 5px;
  border-bottom: 1px solid var(--border);
}

.candidate-reasons {
  color: var(--fg);
  font-size: 12px;
  line-height: 1.5;
}

.accept-manual {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px 16px;
}

.accept-manual > div {
  display: grid;
  gap: 4px;
  min-width: 0;
}

.accept-manual :deep(.el-input) {
  width: 100%;
}

.warning-text {
  color: var(--danger);
}

.result-summary {
  display: grid;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  overflow: hidden;
  background: var(--surface);
}

.result-summary__row {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 14px;
  border-bottom: 1px solid var(--border);
}

.result-summary__row:last-child {
  border-bottom: none;
}

.result-summary__label {
  flex: 0 0 auto;
  color: var(--muted);
  font-size: 12px;
  font-weight: 500;
}

.result-summary__value {
  min-width: 0;
  color: var(--fg);
  font-size: 13px;
  font-weight: 600;
  text-align: right;
  word-break: break-word;
}

@media (max-width: 768px) {
  .admission__context-body {
    padding: 14px 16px;
    align-items: flex-start;
  }

  .toolbar {
    width: 100%;
  }

  .toolbar .el-input {
    width: 100%;
    flex: 1 1 100%;
  }

  .toolbar :deep(.el-button) {
    flex: 1 1 auto;
    margin-left: 0;
  }

  .create-form,
  .accept-manual {
    grid-template-columns: minmax(0, 1fr);
  }

  .detail {
    padding: 12px;
  }

  .detail :deep(.el-descriptions) {
    overflow-x: auto;
  }

  .candidate-card {
    padding: 10px 12px;
  }

  .form-actions :deep(.el-button) {
    flex: 1 1 auto;
    margin-left: 0;
  }
}

@media (prefers-reduced-motion: reduce) {
  .candidate-card {
    transition: none;
  }

  .candidate-card:hover:not(:disabled) {
    transform: none;
  }
}
</style>
