import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { emrSectionLabel, fmtDateTime, labelOf, todayInShanghai } from '@/utils/labels'
import AppShell from '@/components/AppShell.vue'
import AiAssistantDrawer from '@/components/AiAssistantDrawer.vue'
import EmrRecordBook from '@/components/emr/EmrRecordBook.vue'
import { archiveTokenAligned, evidenceDegraded, templatesForConsultationTrack, useEmrEditor } from '@/composables/useEmrEditor'
import {
  useEmrPatientTimeline,
  type EmrPatientBox,
  type EmrTimelineItem,
} from '@/composables/useEmrPatientTimeline'
import {
  allergyStatusLabel,
  buildEmrBookPages,
  clampEmrBookPage,
  emrCategoryLabel,
  filterEmrPatientBoxes,
  nextRecordSeqFor,
  recordStatusLabel,
} from '@/components/emr/emrPatientTimeline'
import { safeMessage } from '@/composables/clinicalAsync'
import { toUserErrorMessage } from '@/utils/userErrorMessage'
import { useAllergy } from '@/composables/useAllergy'
import { useRolePermissions } from '@/composables/useRolePermissions'
import { useAiAssistantStore } from '@/stores/aiAssistant'
import { useAuthStore } from '@/stores/auth'
import { loadQueuePatientOptions, type QueuePatientOption } from '@/composables/useOutpatientCall'
import type { EmrSection } from '@/api/emr'
import {
  appendSupplementSection,
  availableSupplementSections,
  canRemoveSupplementSection,
  removeSupplementSection,
  sectionPlaceholder as resolveSectionPlaceholder,
  type SupplementSectionPreset,
} from './emrSupplementSections'


export function useEmrWorkbench() {
async function selectPatientBox(_box: unknown) { /* target view owns patient selection */ }
const { canEditEmr, canUseAiAssistant } = useRolePermissions()
const { canSignInpatientEmr, canReviewAllergy } = useRolePermissions()
const auth = useAuthStore()
/** ALG-02 登记过敏史权限：沿用 canReviewAllergy（医生 + 护士/护士长，非 ADMIN/QC_OFFICER，与后端 requireClinical 一致）。 */
const canCreateAllergy = computed(() => canReviewAllergy.value)
/** ALG-03 复核过敏史权限：仅医生 DOCTOR/RESIDENT/ATTENDING/CHIEF 且非 ADMIN（与后端 review 的 isDoctor 一致）。 */
const canConfirmAllergy = computed(() => {
  const roles = auth.roles ?? []
  if (roles.includes('ADMIN')) {
    return false
  }
  return roles.some((role) => (
    role === 'DOCTOR' || role === 'RESIDENT' || role === 'ATTENDING' || role === 'CHIEF'
  ))
})
const lockedTrack = computed(() => auth.isOutpatientWorkspace
  ? 'OUTPATIENT'
  : auth.isInpatientWorkspace
    ? 'INPATIENT'
    : null)
const pageTitle = computed(() => {
  if (auth.isOutpatientWorkspace) return '门诊电子病历'
  if (auth.isInpatientWorkspace) return '住院电子病历'
  return '电子病历'
})
const route = useRoute()
const router = useRouter()
const routeEncounterId = () => (typeof route.query.encounterId === 'string' ? route.query.encounterId : '')
const routeRegistrationId = () => (typeof route.query.registrationId === 'string' ? route.query.registrationId.trim() : '')
const routePatientId = () => (typeof route.query.patientId === 'string' ? route.query.patientId.trim() : '')
const routeRecordId = () => {
  const value = route.query.recordId
  const raw = Array.isArray(value) ? value[0] : value
  return typeof raw === 'string' ? raw.trim() : ''
}
const focusedRecordId = computed(() => routeRecordId())
const editor = useEmrEditor()
const availableSupplements = computed<SupplementSectionPreset[]>(() =>
  availableSupplementSections(editor.store.sections))

function addSupplementSection(code: string) {
  if (!editor.visibility.value?.canSaveDraft) return
  editor.setSections(appendSupplementSection(editor.store.sections, code))
}

function removeSupplementSectionByCode(code: string) {
  if (!editor.visibility.value?.canSaveDraft) return
  editor.setSections(removeSupplementSection(editor.store.sections, code))
}

function canRemoveSection(code: string) {
  return canRemoveSupplementSection(editor.store.sections, code)
}

function sectionPlaceholder(section: Pick<EmrSection, 'code' | 'title'>) {
  return resolveSectionPlaceholder(section)
}

function activeOutpatientRegistrationId(): string {
  return (editor.store.current?.registrationId
    || editor.store.registrationId
    || routeRegistrationId()
    || '').trim()
}

function allergyScopeForBox(box: EmrPatientBox) {
  if (lockedTrack.value === 'OUTPATIENT') {
    const regId = activeOutpatientRegistrationId()
    return regId
      ? { purpose: 'OUTPATIENT', registrationId: regId }
      : { purpose: 'OUTPATIENT' }
  }
  return {
    purpose: 'INPATIENT_RECORD',
    encounterId: box.encounterId,
  }
}

const timelineStation = useEmrPatientTimeline(routeEncounterId, {
  preferredPatientId: () => editor.store.current?.patientId || routePatientId() || '',
  allergyContext: allergyScopeForBox,
})
const allergyStation = useAllergy()
const bookRef = ref<InstanceType<typeof EmrRecordBook> | null>(null)
const assistant = useAiAssistantStore()
const templateId = ref('')
const title = ref('')
const recordDate = ref(todayInShanghai())
const patientId = ref('')
const archiveOpen = ref(false)
const createDialogOpen = ref(false)
const createEncounterId = ref('')
const exportFormat = ref<'PDF' | 'JSON'>('PDF')
const attestation = ref('已阅读并确认病历内容')
const fromVersion = ref(1)
const toVersion = ref(1)
const degraded = computed(() => evidenceDegraded(editor.store.evidence))
const visibleTemplates = computed(() => templatesForConsultationTrack(editor.templates.value, editor.store.category))
const archiveReady = computed(() => archiveTokenAligned(
  editor.boundArchiveType.value,
  editor.archiveType.value,
  editor.confirmationId.value,
))
const bookPageIndex = ref(0)
const bookPages = computed(() => buildEmrBookPages(
  timelineStation.selectedPatient.value,
  timelineStation.timeline.value,
))
watch(
  () => editor.store.current?.patientId ?? '',
  async (nextPatientId) => {
    const pid = nextPatientId.trim()
    if (!pid || lockedTrack.value !== 'OUTPATIENT') {
      return
    }
    if (timelineStation.selectedPatientId.value === pid) {
      return
    }
    const matched = timelineStation.patients.value.find((item) => item.patientId === pid)
    if (matched) {
      await timelineStation.selectPatient(matched)
    }
  },
)

watch(() => route.query.recordId, async (value, oldValue) => {
  const recordId = typeof value === 'string' ? value.trim() : ''
  const previousRecordId = typeof oldValue === 'string' ? oldValue.trim() : ''
  if (!recordId || recordId === previousRecordId) return
  const currentEncounterId = routeEncounterId().trim()
    || timelineStation.selectedPatient.value?.encounterId
    || ''
  if (!currentEncounterId) return
  if (await timelineStation.selectEncounter(currentEncounterId)) {
    syncSelectedPatientContext()
    await timelineStation.refreshSelected()
  }
})

function syncSelectedPatientContext(): boolean {
  const box = timelineStation.selectedPatient.value
  if (!box || lockedTrack.value === 'OUTPATIENT') {
    return false
  }
  const track = lockedTrack.value ?? 'INPATIENT'
  const changed = editor.store.encounterId !== box.encounterId || editor.store.category !== track
  if (changed) {
    editor.invalidateLoads()
  }
  editor.store.adoptTrack(lockedTrack.value ?? 'INPATIENT')
  if (changed) {
    editor.store.resetDetail()
  }
  editor.store.encounterId = box.encounterId
  return changed
}

function syncRouteEncounterId(encounterId: string) {
  if (!encounterId || routeEncounterId() === encounterId) {
    return
  }
  if (typeof router.replace !== 'function') {
    return
  }
  void router.replace({ path: route.path, query: { ...route.query, encounterId } })
}

function switchCategory(value: string | number | boolean | undefined) {
  const next = lockedTrack.value ?? (value === 'OUTPATIENT' ? 'OUTPATIENT' : 'INPATIENT')
  editor.invalidateLoads()
  editor.store.setCategory(next)
  const selected = visibleTemplates.value.find((item) => item.templateId === templateId.value)
  if (!selected) {
    templateId.value = visibleTemplates.value[0]?.templateId ?? ''
  }
}

function createPatientLabel(box: EmrPatientBox): string {
  const name = box.patientName || '患者未命名'
  const diagnosis = box.admissionDiagnosisName || '诊断待补充'
  return `${name} · ${box.inpatientNo} · ${diagnosis}`
}

// 门诊新建病历患者选择器：今日候诊队列（姓名+排队号），选中同步挂号单
const queuePatientOptions = ref<QueuePatientOption[]>([])
async function loadQueuePatients() {
  queuePatientOptions.value = await loadQueuePatientOptions()
}
function onQueuePatientSelect(patient: string) {
  const hit = queuePatientOptions.value.find((item) => item.value === patient)
  if (hit) editor.store.registrationId = hit.registrationId
}

function openCreateDialog() {
  if (editor.store.category === 'INPATIENT') {
    // 患者选择范围与盒子一致：本人管辖 ∪ 本科室在院（后端新建时再做权限校验）
    const boxes = timelineStation.patients.value
    if (!boxes.length) {
      safeMessage('warning', '当前暂无本科室在院患者，无法新建病历')
      return
    }
    const current = boxes.find((box) => box.encounterId === editor.store.encounterId)
      ?? timelineStation.selectedPatient.value
      ?? boxes[0]
    createEncounterId.value = current.encounterId
  }
  if (!visibleTemplates.value.some((item) => item.templateId === templateId.value)) {
    templateId.value = visibleTemplates.value[0]?.templateId ?? ''
  }
  title.value = ''
  recordDate.value = todayInShanghai()
  if (editor.store.category === 'OUTPATIENT') {
    patientId.value = timelineStation.selectedPatient.value?.patientId ?? patientId.value
    void loadQueuePatients()
  }
  createDialogOpen.value = true
}

async function createRecord() {
  const template = visibleTemplates.value.find((item) => item.templateId === templateId.value)
  if (!template || !title.value.trim()) {
    safeMessage('warning', '请选择模板并填写标题')
    return
  }
  if (editor.store.category === 'OUTPATIENT'
    && (!patientId.value.trim() || !editor.store.registrationId.trim())) {
    safeMessage('warning', '请先选择今日候诊患者以带入挂号单号')
    return
  }
  const previousRecordId = editor.store.current?.recordId ?? ''
  try {
    let recordScope = {
      encounterId: '',
      registrationId: editor.store.registrationId,
      recordType: template.recordType,
      recordDate: recordDate.value,
    }
    if (editor.store.category === 'INPATIENT') {
      const box = timelineStation.patients.value.find((item) => item.encounterId === createEncounterId.value)
      if (!box) {
        safeMessage('warning', '请选择本科室在院患者')
        return
      }
      // 先切换到所选患者（同步编辑器 encounter 与盒子/时间轴），再按该患者新建
      if (editor.store.encounterId !== box.encounterId
        || timelineStation.selectedPatientId.value !== box.patientId) {
        await selectPatientBox(box)
      }
      recordScope = {
        encounterId: box.encounterId,
        registrationId: '',
        recordType: template.recordType,
        recordDate: recordDate.value,
      }
    }
    // 同日同类型病历自动递增 recordSeq（后端缺省 1，会在同日同类型第二条时触发唯一冲突）
    const recordSeq = nextRecordSeqFor(recordScope, timelineStation.timeline.value, editor.store.records)
    await editor.createRecord({
      templateId: template.templateId,
      recordType: template.recordType,
      title: title.value.trim(),
      recordDate: recordDate.value,
      recordSeq,
      creationSource: 'MANUAL',
      patientId: patientId.value.trim(),
    })
    if (editor.store.current && editor.store.current.recordId !== previousRecordId) {
      createDialogOpen.value = false
      // 创建成功后同步刷新病历书时间轴与患者列表（含最近病历/数量）
      await refreshTimelineAndPatients()
    }
  } catch (error) {
    safeMessage('error', toUserErrorMessage(error, '新建病历失败'))
  }
}

async function refreshBook() {
  try {
    if (timelineStation.selectedPatient.value) {
      await timelineStation.refreshSelected()
    } else {
      await timelineStation.loadPatients()
    }
  } catch (error) {
    safeMessage('error', toUserErrorMessage(error, '刷新病历书失败'))
  }
}

watch(
  () => ({
    recordId: editor.store.current?.recordId ?? '',
    versionId: editor.store.current?.currentVersionId ?? '',
    status: editor.store.current?.status ?? '',
    reviewStage: editor.store.current?.reviewStage ?? '',
  }),
  (next, prev) => {
    if (!next.recordId || next.recordId !== prev.recordId) {
      return
    }
    const versionChanged = Boolean(next.versionId) && next.versionId !== prev.versionId
    const statusChanged = next.status !== prev.status || next.reviewStage !== prev.reviewStage
    if (!versionChanged && !statusChanged) {
      return
    }
    void refreshBook()
    void refreshTimelineAndPatients()
  },
)

watch(
  () => ({
    recordId: editor.store.current?.recordId ?? '',
    unresolvedCount: editor.unresolvedCount.value,
  }),
  (next, prev) => {
    if (!next.recordId || next.recordId !== prev.recordId) {
      return
    }
    if (next.unresolvedCount >= prev.unresolvedCount) {
      return
    }
    void refreshBook()
  },
)

async function openArchive() {
  archiveOpen.value = true
  try {
    await editor.selectArchiveType('PDF')
  } catch (error) {
    safeMessage('error', toUserErrorMessage(error, '获取归档确认令牌失败'))
  }
}

async function onArchiveType(value: string | number | boolean | undefined) {
  try {
    await editor.selectArchiveType(value === 'JSON' ? 'JSON' : 'PDF')
  } catch (error) {
    safeMessage('error', toUserErrorMessage(error, '获取归档确认令牌失败'))
  }
}

async function confirmArchive() {
  try {
    const ok = await editor.confirmArchive()
    if (ok) {
      archiveOpen.value = false
    }
  } catch (error) {
    safeMessage('error', toUserErrorMessage(error, '归档失败'))
  }
}

async function exportRecord() {
  try {
    await editor.exportCurrent(exportFormat.value)
  } catch (error) {
    safeMessage('error', toUserErrorMessage(error, '导出失败'))
  }
}

interface InlineAllergyDraft {
  allergenName: string
  allergyType: string
  severity: string
  reaction: string
}

/**
 * ALG-01～05 过敏史实际协议值（后端 AllergyService）：
 * - purpose 仅接受 INPATIENT_RECORD（带 encounterId）/ NURSING / OUTPATIENT / INPATIENT_APPLICATION；
 * - 复核决定 DECISIONS = CONFIRMED / EXCLUDED / PENDING / NONE_KNOWN
 *   （确认无已知过敏 = NONE_KNOWN 且 allergyId 为空；确认待核条目 = CONFIRMED + allergyId）。
 */
const ALLERGY_PURPOSE = 'INPATIENT_RECORD'
const ALLERGY_REVIEW_CONFIRM_NONE_KNOWN = 'NONE_KNOWN'
const ALLERGY_REVIEW_CONFIRM_ITEM = 'CONFIRMED'

function currentAllergyContext() {
  const box = timelineStation.selectedPatient.value
  const profile = timelineStation.allergyProfile.value
  if (!box || !profile) {
    return null
  }
  return { box, profile }
}

async function refreshTimelineAndPatients() {
  await timelineStation.refreshSelected()
  await timelineStation.loadPatients()
}

/**
 * 第 1 页内联核实/登记过敏史后立即刷新时间轴与患者列表，
 * 让第 1 页过敏状态、顶部患者卡片标签与目录红色预警同步更新/消除。
 */
async function confirmNoneKnownAllergy() {
  // ALG-03 复核仅医生可调用（与后端 isDoctor 一致），护士/护士长不触发写接口
  if (!canConfirmAllergy.value || allergyStation.submitting.value) {
    return
  }
  const context = currentAllergyContext()
  if (!context) {
    return
  }
  const patientId = context.box.patientId
  try {
    // ALG-03 复核契约：decision=NONE_KNOWN 时 allergyId 必须为空
    await allergyStation.reviewAllergy(patientId, {
      version: context.profile.version,
      decision: ALLERGY_REVIEW_CONFIRM_NONE_KNOWN,
      allergyId: null,
      ...allergyScopeForBox(context.box),
    })
    if (timelineStation.selectedPatient.value?.patientId !== patientId) {
      return
    }
    safeMessage('success', '已确认无已知过敏')
    await refreshTimelineAndPatients()
  } catch (error) {
    if (timelineStation.selectedPatient.value?.patientId !== patientId) {
      return
    }
    safeMessage('error', toUserErrorMessage(error, '过敏史核实失败'))
    await refreshTimelineAndPatients()
  }
}

async function confirmAllergyItem(allergyId: string) {
  // ALG-03 复核仅医生可调用（与后端 isDoctor 一致），护士/护士长不触发写接口
  if (!canConfirmAllergy.value || allergyStation.submitting.value) {
    return
  }
  const context = currentAllergyContext()
  if (!context || !allergyId) {
    return
  }
  const patientId = context.box.patientId
  try {
    // ALG-03 复核契约：确认待核过敏条目 decision=CONFIRMED + allergyId
    await allergyStation.reviewAllergy(patientId, {
      version: context.profile.version,
      decision: ALLERGY_REVIEW_CONFIRM_ITEM,
      allergyId,
      ...allergyScopeForBox(context.box),
    })
    if (timelineStation.selectedPatient.value?.patientId !== patientId) {
      return
    }
    safeMessage('success', '已确认该过敏条目')
    await refreshTimelineAndPatients()
  } catch (error) {
    if (timelineStation.selectedPatient.value?.patientId !== patientId) {
      return
    }
    safeMessage('error', toUserErrorMessage(error, '过敏条目确认失败'))
    await refreshTimelineAndPatients()
  }
}

async function createAllergyInline(payload: InlineAllergyDraft) {
  // ALG-02 登记对医生与护理开放（与后端 create 的 requireClinical 一致）
  if (!canCreateAllergy.value || allergyStation.submitting.value) {
    return
  }
  const context = currentAllergyContext()
  if (!context) {
    return
  }
  const allergenName = payload.allergenName.trim()
  if (!allergenName) {
    safeMessage('warning', '请填写过敏原名称')
    return
  }
  const patientId = context.box.patientId
  try {
    await allergyStation.createAllergy(patientId, {
      allergyType: payload.allergyType || 'DRUG',
      allergenName,
      reaction: payload.reaction.trim() || null,
      severity: payload.severity || 'MODERATE',
      ...allergyScopeForBox(context.box),
    })
    if (timelineStation.selectedPatient.value?.patientId !== patientId) {
      return
    }
    safeMessage('success', '过敏史已登记')
    bookRef.value?.closeAllergyForm?.()
    await refreshTimelineAndPatients()
  } catch (error) {
    if (timelineStation.selectedPatient.value?.patientId !== patientId) {
      return
    }
    safeMessage('error', toUserErrorMessage(error, '过敏史登记失败'))
  }
}

  return {
    canEditEmr, canUseAiAssistant, canSignInpatientEmr, canReviewAllergy, auth, canCreateAllergy, canConfirmAllergy, lockedTrack, pageTitle, route, router, routeEncounterId, routeRecordId, focusedRecordId, editor, availableSupplements, addSupplementSection, removeSupplementSectionByCode, canRemoveSection, sectionPlaceholder, timelineStation, allergyStation, bookRef, assistant, templateId, title, recordDate, patientId, archiveOpen, createDialogOpen, createEncounterId, exportFormat, attestation, fromVersion, toVersion, degraded, visibleTemplates, archiveReady, bookPageIndex, bookPages, switchCategory, createPatientLabel, queuePatientOptions, loadQueuePatients, onQueuePatientSelect, refreshBook, onArchiveType, confirmArchive, exportRecord, ALLERGY_PURPOSE, ALLERGY_REVIEW_CONFIRM_NONE_KNOWN, ALLERGY_REVIEW_CONFIRM_ITEM, currentAllergyContext, refreshTimelineAndPatients, confirmNoneKnownAllergy, confirmAllergyItem, createAllergyInline
  }
}
