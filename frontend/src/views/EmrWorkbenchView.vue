<script setup lang="ts">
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
import { useAllergy } from '@/composables/useAllergy'
import { useRolePermissions } from '@/composables/useRolePermissions'
import { useAiAssistantStore } from '@/stores/aiAssistant'
import { useAuthStore } from '@/stores/auth'
import { loadQueuePatientOptions, type QueuePatientOption } from '@/composables/useOutpatientCall'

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
const routeRecordId = () => {
  const value = route.query.recordId
  const raw = Array.isArray(value) ? value[0] : value
  return typeof raw === 'string' ? raw.trim() : ''
}
const focusedRecordId = computed(() => routeRecordId())
const editor = useEmrEditor()
const timelineStation = useEmrPatientTimeline(routeEncounterId)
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
const patientKeyword = ref('')
const filteredPatients = computed(() => filterEmrPatientBoxes(
  timelineStation.patients.value,
  patientKeyword.value,
))
watch(() => timelineStation.selectedPatientId.value, () => {
  bookPageIndex.value = 0
  syncSelectedPatientContext()
}, { flush: 'sync' })
watch(bookPages, (pages) => {
  bookPageIndex.value = clampEmrBookPage(bookPageIndex.value, pages.length)
})
// 已在 /emr 时 AI navigate 带 query 跳转不会重新挂载，须监听 encounterId 变化并切换患者盒子；
// query 缺失/匹配不到（无权限或失效）时回退当前患者/首个患者，避免白屏。
watch(() => route.query.encounterId, async (value) => {
  const encounterId = typeof value === 'string' ? value.trim() : ''
  if (encounterId && await timelineStation.selectEncounter(encounterId)) {
    syncSelectedPatientContext()
    return
  }
  if (encounterId && !timelineStation.patients.value.length) {
    await timelineStation.loadPatients(encounterId)
    return
  }
  const fallback = timelineStation.selectedPatient.value ?? timelineStation.patients.value[0]
  if (fallback) {
    if (timelineStation.selectedPatientId.value !== fallback.patientId) {
      await selectPatientBox(fallback)
    } else if (syncSelectedPatientContext()) {
      // 无效/清空 query 回退当前患者时编辑详情被 reset，补一次加载恢复回退患者记录
      void editor.loadRecords()
    }
  }
})
// 同患者新建草稿后 AI 跳转 /emr?encounterId=E&recordId=R：刷新时间轴/病历本以显示刚创建的新草稿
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

onMounted(async () => {
  try {
    await editor.loadTemplates()
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '病历加载失败')
  }
  if (editor.store.encounterId || editor.store.registrationId) {
    try {
      await editor.loadRecords()
    } catch (error) {
      safeMessage('error', error instanceof Error ? error.message : '病历加载失败')
    }
  }
  try {
    await timelineStation.loadPatients()
  } catch {
    // 患者盒子加载失败仅记录 timelineStation.patientsError，不阻断既有病历加载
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

async function selectPatientBox(box: EmrPatientBox) {
  bookPageIndex.value = 0
  if (lockedTrack.value !== 'OUTPATIENT') {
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
  }
  await timelineStation.selectPatient(box)
  // 手动点击患者盒子后同步 URL query，避免“刷新患者”或重复导航按旧 query 重置回旧患者
  syncRouteEncounterId(box.encounterId)
}

function timelineRecordTrack(item: EmrTimelineItem): 'INPATIENT' | 'OUTPATIENT' {
  return item.record.emrCategory === 'OUTPATIENT' ? 'OUTPATIENT' : 'INPATIENT'
}

function timelineSameTrack(item: EmrTimelineItem): boolean {
  return timelineRecordTrack(item) === (lockedTrack.value ?? editor.store.category)
}

function timelineReadonlyHint(item: EmrTimelineItem): string {
  if (timelineSameTrack(item)) {
    return ''
  }
  return item.record.emrCategory === 'OUTPATIENT'
    ? '门诊病历请在门诊工作站编辑'
    : '住院病历请在住院工作站编辑'
}

function canOpenTimelineRecord(item: EmrTimelineItem): boolean {
  return Boolean(canEditEmr.value) && timelineSameTrack(item)
}

async function openTimelineRecord(item: EmrTimelineItem) {
  const recordTrack = timelineRecordTrack(item)
  const workstationTrack = lockedTrack.value ?? editor.store.category
  if (recordTrack !== workstationTrack) {
    safeMessage('warning', timelineReadonlyHint(item))
    return
  }
  if (!canEditEmr.value) {
    safeMessage('warning', '当前角色无病历编辑权限')
    return
  }
  if (recordTrack === 'INPATIENT' && item.record.encounterId) {
    editor.store.adoptTrack('INPATIENT')
    editor.store.encounterId = item.record.encounterId
  } else if (recordTrack === 'OUTPATIENT' && item.record.registrationId) {
    editor.store.adoptTrack('OUTPATIENT')
    editor.store.registrationId = item.record.registrationId
  }
  try {
    await editor.openRecord(item.record.recordId)
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '打开病历失败')
  }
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
  if (editor.store.category === 'OUTPATIENT' && !editor.store.registrationId.trim()) {
    safeMessage('warning', '请先填写挂号单号')
    return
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
  if (editor.store.category === 'OUTPATIENT' && !patientId.value.trim()) {
    safeMessage('warning', '门诊病历需要选择患者')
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
    safeMessage('error', error instanceof Error ? error.message : '新建病历失败')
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
    safeMessage('error', error instanceof Error ? error.message : '刷新病历书失败')
  }
}

async function openArchive() {
  archiveOpen.value = true
  try {
    await editor.selectArchiveType('PDF')
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '获取归档确认令牌失败')
  }
}

async function onArchiveType(value: string | number | boolean | undefined) {
  try {
    await editor.selectArchiveType(value === 'JSON' ? 'JSON' : 'PDF')
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '获取归档确认令牌失败')
  }
}

async function confirmArchive() {
  try {
    const ok = await editor.confirmArchive()
    if (ok) {
      archiveOpen.value = false
    }
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '归档失败')
  }
}

async function exportRecord() {
  try {
    await editor.exportCurrent(exportFormat.value)
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '导出失败')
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
      purpose: ALLERGY_PURPOSE,
      encounterId: context.box.encounterId,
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
    safeMessage('error', error instanceof Error ? error.message : '过敏史核实失败')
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
      purpose: ALLERGY_PURPOSE,
      encounterId: context.box.encounterId,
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
    safeMessage('error', error instanceof Error ? error.message : '过敏条目确认失败')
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
      purpose: ALLERGY_PURPOSE,
      encounterId: context.box.encounterId,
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
    safeMessage('error', error instanceof Error ? error.message : '过敏史登记失败')
  }
}
</script>

<template>
  <AppShell :title="pageTitle">
    <div class="emr-page">
      <header class="emr-header">
        <div class="emr-header-main">
          <span class="eyebrow">{{ editor.store.category === 'OUTPATIENT' ? '门诊电子病历' : '住院电子病历' }}</span>
          <h2>{{ pageTitle }}</h2>
          <p v-if="editor.store.current">
            {{ editor.store.current.title }} · {{ editor.store.current.recordNo }}
          </p>
          <p v-else>点击患者盒子查看病历书，或新建病历开始书写。</p>
        </div>
        <div class="emr-header-actions">
          <el-radio-group v-if="!lockedTrack" :model-value="editor.store.category" @change="switchCategory">
            <el-radio-button value="INPATIENT">住院</el-radio-button>
            <el-radio-button value="OUTPATIENT">门诊</el-radio-button>
          </el-radio-group>
          <el-button type="primary" plain @click="refreshBook">刷新病历书</el-button>
          <template v-if="!auth.isOutpatientWorkspace">
            <el-button v-if="canUseAiAssistant" @click="assistant.open = true">AI 助手</el-button>
          </template>
        </div>
      </header>

      <el-alert v-if="editor.store.errorMessage" type="error" show-icon :title="editor.store.errorMessage" />

      <section class="card patient-boxes">
        <div class="section-head">
          <h3>患者病历 <span class="count">{{ timelineStation.patients.value.length }}</span></h3>
          <div class="section-head-tools">
            <el-input
              v-model.trim="patientKeyword"
              clearable
              class="patient-search-input"
              placeholder="搜索患者姓名 / 患者编号 / 住院号 / 诊断"
            />
            <span class="patient-search-count">{{ filteredPatients.length }} / {{ timelineStation.patients.value.length }}</span>
            <div class="section-head-actions">
              <el-button v-if="canEditEmr" type="primary" size="small" @click="openCreateDialog">新建病历</el-button>
              <el-button size="small" @click="timelineStation.loadPatients()">刷新患者</el-button>
            </div>
          </div>
        </div>
        <div v-if="timelineStation.loadingPatients.value" class="state-text">患者列表加载中…</div>
        <template v-else>
          <el-alert
            v-if="timelineStation.patientsError.value"
            type="error"
            show-icon
            :title="timelineStation.patientsError.value"
            :closable="false"
          />
          <div v-else-if="!timelineStation.patients.value.length" class="empty-hint">当前暂无在管患者</div>
          <div
            v-else-if="patientKeyword.trim() && filteredPatients.length === 0"
            class="empty-hint patient-search-empty"
          >
            <span>未找到匹配的患者</span>
            <el-button size="small" @click="patientKeyword = ''">清空搜索</el-button>
          </div>
          <div v-else class="patient-box-grid">
            <button
              v-for="box in filteredPatients"
              :key="box.patientId"
              type="button"
              class="emr-patient-box"
              :class="{ active: timelineStation.selectedPatientId.value === box.patientId }"
              @click="selectPatientBox(box)"
            >
              <span class="box-head">
                <strong>{{ box.patientName || '患者未命名' }}</strong>
                <span class="box-no">{{ box.inpatientNo }}</span>
              </span>
              <span class="box-line">
                患者编号 {{ box.patientId }} · {{ box.admissionDiagnosisName || '未填写诊断' }}
              </span>
              <span class="box-line">
                病区 {{ box.wardId ? '已分配' : '未分配' }} · 床位 {{ box.bedId ? '已分床' : '未分床' }}
              </span>
              <span class="box-tags">
                <el-tag
                  size="small"
                  :type="box.allergyStatus === 'HAS_ALLERGY' ? 'danger' : box.allergyStatus === 'UNKNOWN' ? 'warning' : 'info'"
                >
                  过敏史：{{ allergyStatusLabel(box.allergyStatus) }}
                </el-tag>
                <el-tag size="small" type="info">病历 {{ box.recordCount }}</el-tag>
              </span>
              <span class="box-latest">
                <span class="box-latest-label">最近病历</span>
                <template v-if="box.latestRecordTitle">
                  {{ box.latestRecordDate || '日期未填写' }} · {{ box.latestRecordTitle }}
                  <span class="box-latest-meta">
                    {{ recordStatusLabel(box.latestRecordStatus) }} · {{ emrCategoryLabel(box.latestRecordEmrCategory) }}
                  </span>
                </template>
                <template v-else>暂未记录病历</template>
              </span>
            </button>
          </div>
        </template>
      </section>

      <section
        v-if="timelineStation.selectedPatient.value"
        class="patient-detail emr-timeline-book"
      >
        <div v-if="timelineStation.timelineLoading.value" class="state-text">时间轴加载中…</div>
        <div v-if="timelineStation.timelineError.value" class="timeline-error">
          <el-alert
            type="error"
            show-icon
            :title="timelineStation.timelineError.value"
            :closable="false"
          />
          <el-button size="small" @click="timelineStation.refreshSelected()">重试</el-button>
        </div>
        <EmrRecordBook
          v-if="timelineStation.selectedPatient.value && bookPages.length"
          ref="bookRef"
          :patient="timelineStation.selectedPatient.value"
          :pages="bookPages"
          :page-index="bookPageIndex"
          :allergy-profile="timelineStation.allergyProfile.value"
          :allergy-loading="timelineStation.allergyLoading.value"
          :allergy-error="timelineStation.allergyError.value"
          :can-open-record="canOpenTimelineRecord"
          :readonly-hint="timelineReadonlyHint"
          :focus-record-id="focusedRecordId"
          :highlight-pending-sign="canSignInpatientEmr"
          :can-create-allergy="canCreateAllergy"
          :can-confirm-allergy="canConfirmAllergy"
          :can-review-allergy="canReviewAllergy"
          :allergy-submitting="allergyStation.submitting.value"
          @update:page-index="bookPageIndex = $event"
          @open-record="openTimelineRecord"
          @retry-allergy="timelineStation.refreshSelected()"
          @confirm-none-known="confirmNoneKnownAllergy"
          @create-allergy="createAllergyInline"
          @confirm-allergy-item="confirmAllergyItem"
        />
      </section>

      <section v-if="editor.store.current" class="emr-editor">
          <div class="card record-card">
            <div class="record-meta">
              <div>
                <strong>{{ editor.store.current.title }}</strong>
                <small>{{ editor.store.current.recordNo }} · {{ emrCategoryLabel(editor.store.current.emrCategory) }}</small>
              </div>
              <el-tag :type="editor.store.current.status === 'SIGNED' ? 'success' : 'warning'">
                {{ recordStatusLabel(editor.store.current.status) }}
              </el-tag>
            </div>
            <el-alert
              v-if="editor.unresolvedCount.value > 0"
              type="error"
              show-icon
              :title="`有 ${editor.unresolvedCount.value} 条未解冲突，不能签名`"
            />
            <div class="section-list">
              <label v-for="section in editor.store.sections" :key="section.code" class="section-field">
                <span>{{ section.title }}</span>
                <el-input
                  v-model="section.content"
                  type="textarea"
                  :autosize="{ minRows: 2, maxRows: 8 }"
                  :placeholder="section.title"
                />
              </label>
            </div>
            <div class="action-bar">
              <el-button v-if="editor.visibility.value?.canSaveDraft" @click="editor.saveDraft()">保存草稿</el-button>
              <el-button v-if="editor.visibility.value?.canValidate" @click="editor.validateCurrent()">校验</el-button>
              <el-button v-if="editor.visibility.value?.canSubmitReview" @click="editor.submitReview()">提交审核</el-button>
              <el-button v-if="editor.visibility.value?.canWithdrawReview" @click="editor.withdrawReview()">撤回审签</el-button>
              <el-button v-if="editor.visibility.value?.canAmend" @click="editor.amend('医生修订')">修订</el-button>
              <el-button v-if="editor.visibility.value?.canArchive" @click="openArchive">两段归档</el-button>
              <el-radio-group v-if="editor.visibility.value?.canExport" v-model="exportFormat">
                <el-radio-button value="PDF">PDF</el-radio-button>
                <el-radio-button value="JSON">JSON</el-radio-button>
              </el-radio-group>
              <el-button v-if="editor.visibility.value?.canExport" @click="exportRecord">导出</el-button>
              <span class="action-spacer" />
              <el-button v-if="editor.visibility.value?.canSign" type="primary" @click="editor.sign(attestation)">签名</el-button>
            </div>
          </div>

          <div class="card">
            <el-tabs>
              <el-tab-pane label="版本与差异">
                <el-timeline>
                  <el-timeline-item v-for="item in editor.store.versions" :key="item.versionId" :timestamp="fmtDateTime(item.createdAt)">
                    v{{ item.versionNo }} {{ labelOf(item.versionStatus) }} {{ labelOf(item.source) }}
                  </el-timeline-item>
                </el-timeline>
                <div class="diff-row">
                  <el-input-number v-model="fromVersion" :min="1" />
                  <el-input-number v-model="toVersion" :min="1" />
                  <el-button @click="editor.loadDiff(fromVersion, toVersion)">对比</el-button>
                </div>
                <el-table v-if="editor.store.diff" :data="editor.store.diff.changes">
                  <el-table-column label="章节"><template #default="{ row }">{{ emrSectionLabel(row.sectionCode) }}</template></el-table-column>
                  <el-table-column label="字段"><template #default="{ row }">{{ labelOf(row.fieldCode) }}</template></el-table-column>
                  <el-table-column label="变更"><template #default="{ row }">{{ labelOf(row.changeType) }}</template></el-table-column>
                </el-table>
              </el-tab-pane>
              <el-tab-pane label="证据">
                <el-alert v-if="degraded" type="warning" show-icon title="证据不足或已降级：缺少锁定的 ragDocVersion，或 支持状态为未命中/冲突。不能把缺失当成无异常。" />
                <el-table :data="editor.store.evidence">
                  <el-table-column label="章节"><template #default="{ row }">{{ emrSectionLabel(row.sectionCode) }}</template></el-table-column>
                  <el-table-column label="支持状态"><template #default="{ row }">{{ labelOf(row.supportStatus) }}</template></el-table-column>
                  <el-table-column label="锁定版本">
                    <template #default="{ row }">
                      <el-tag type="success">{{ row.ragDocVersion || '未锁定' }}</el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column prop="excerpt" label="摘录" />
                </el-table>
              </el-tab-pane>
              <el-tab-pane label="冲突">
                <el-empty v-if="!editor.store.conflicts.length" description="暂无冲突" :image-size="56" />
                <div v-for="item in editor.store.conflicts" :key="item.conflictId" class="conflict">
                  <p>{{ emrSectionLabel(item.sectionCode) }}：{{ item.wrongText }}</p>
                  <p>依据 {{ item.actualFact }}，建议 {{ item.suggestedFix }}</p>
                  <el-button v-if="!item.resolved" @click="editor.resolveConflict(item.conflictId, true)">采纳建议并解决</el-button>
                  <el-tag v-else>已解决</el-tag>
                </div>
              </el-tab-pane>
            </el-tabs>
          </div>
      </section>
    </div>

    <el-dialog v-model="createDialogOpen" title="新建病历" width="460px">
      <el-form label-position="top">
        <el-form-item v-if="editor.store.category === 'INPATIENT'" label="患者（本科室在院）">
          <el-select
            v-model="createEncounterId"
            filterable
            placeholder="选择患者"
            style="width: 100%"
          >
            <el-option
              v-if="createEncounterId && !timelineStation.patients.value.some((box) => box.encounterId === createEncounterId)"
              label="请选择患者"
              :value="createEncounterId"
              disabled
            />
            <el-option
              v-for="box in timelineStation.patients.value"
              :key="box.encounterId"
              :label="createPatientLabel(box)"
              :value="box.encounterId"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="模板">
          <el-select v-model="templateId" placeholder="请选择模板">
            <el-option v-if="templateId && !visibleTemplates.some((item) => item.templateId === templateId)" label="请选择模板" :value="templateId" disabled />
            <el-option v-for="item in visibleTemplates" :key="item.templateId" :label="item.name" :value="item.templateId" />
          </el-select>
        </el-form-item>
        <el-form-item label="标题"><el-input v-model="title" placeholder="病历标题" /></el-form-item>
        <el-form-item label="日期"><el-input v-model="recordDate" /></el-form-item>
        <el-form-item v-if="editor.store.category === 'OUTPATIENT'" label="患者">
          <el-select
            v-model="patientId"
            filterable
            allow-create
            default-first-option
            placeholder="从今日候诊队列选择患者"
            style="width: 100%"
            @change="onQueuePatientSelect"
          >
            <el-option v-for="item in queuePatientOptions" :key="item.registrationId" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createDialogOpen = false">取消</el-button>
        <el-button type="primary" @click="createRecord">创建病历</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="archiveOpen" title="确认归档">
      <p>归档后病历将锁定为只读版本，请确认内容无误后选择归档格式。</p>
      <el-radio-group :model-value="editor.archiveType.value" @change="onArchiveType">
        <el-radio value="PDF">PDF</el-radio>
        <el-radio value="JSON">JSON</el-radio>
      </el-radio-group>
      <template #footer>
        <el-button @click="archiveOpen = false">取消</el-button>
        <el-button type="primary" :disabled="!archiveReady" @click="confirmArchive">确认归档</el-button>
      </template>
    </el-dialog>
    <AiAssistantDrawer v-if="!auth.isOutpatientWorkspace" @refreshed="editor.loadRecords()" />
  </AppShell>
</template>

<style scoped>
.emr-page { display: grid; gap: 14px; }
.emr-header {
  display: flex; align-items: flex-end; justify-content: space-between; gap: 16px; flex-wrap: wrap;
  padding: 16px 18px; border: 1px solid var(--border); border-radius: var(--radius-lg);
  background: var(--surface); box-shadow: var(--shadow-sm);
}
.eyebrow { color: var(--accent); font: 600 10px/1.2 var(--font-mono); letter-spacing: .08em; }
.emr-header h2 { margin: 4px 0 2px; font-size: 20px; }
.emr-header p { margin: 0; color: var(--muted); font-size: 12px; }
.emr-header-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.emr-editor { display: grid; gap: 14px; min-width: 0; }
.card {
  padding: 16px; border: 1px solid var(--border); border-radius: var(--radius-lg);
  background: var(--surface); box-shadow: var(--shadow-sm);
}
.card h3 { margin: 0 0 12px; font-size: 13px; }
.card h3 .count { color: var(--muted); font-weight: 400; }
.record-meta { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; margin-bottom: 14px; }
.record-meta strong { display: block; font-size: 16px; }
.record-meta small { color: var(--muted); font-size: 11px; }
.section-list { display: grid; gap: 14px; margin-top: 12px; }
.section-field { display: grid; gap: 6px; }
.section-field > span {
  color: var(--accent); font-size: 12px; font-weight: 700;
  padding-left: 8px; border-left: 3px solid var(--accent);
}
.action-bar {
  display: flex; align-items: center; gap: 8px; flex-wrap: wrap;
  margin-top: 16px; padding-top: 14px; border-top: 1px solid var(--border);
}
.action-spacer { flex: 1; }
.diff-row { display: flex; gap: 8px; align-items: center; margin: 10px 0; flex-wrap: wrap; }
.conflict {
  margin-bottom: 12px;
  padding: 12px 14px;
  border: 1px solid color-mix(in oklch, var(--warning) 28%, var(--border));
  border-left: 4px solid var(--warning);
  border-radius: var(--radius-md);
  background: var(--warning-soft);
  color: var(--fg);
}
.section-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; margin-bottom: 12px; flex-wrap: wrap; }
.section-head h3 { margin: 0; }
.section-head-tools { display: flex; align-items: center; justify-content: flex-end; gap: 8px; flex: 1; flex-wrap: wrap; }
.section-head-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.patient-search-input { width: min(280px, 100%); }
.patient-search-count { color: var(--muted); font: 600 11px/1.2 var(--font-mono); white-space: nowrap; font-variant-numeric: tabular-nums; }
.patient-search-empty { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.state-text, .empty-hint { margin: 0; color: var(--muted); font-size: 12px; padding: 12px 0; }
.patient-box-grid {
  display: grid; grid-template-columns: repeat(auto-fill, minmax(220px, 1fr)); gap: 10px;
}
.emr-patient-box {
  display: grid; gap: 6px; padding: 12px; text-align: left; cursor: pointer;
  border: 1px solid var(--border); border-radius: var(--radius-md); background: var(--bg); color: var(--fg);
  transition:
    border-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    background-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    box-shadow var(--duration-fast, 140ms) var(--ease-out, ease-out),
    transform var(--duration-fast, 140ms) var(--ease-out, ease-out);
}
.emr-patient-box:hover {
  border-color: var(--accent);
  box-shadow: var(--shadow-sm);
  transform: translateY(-1px);
}
.emr-patient-box:active { transform: translateY(0.5px); }
.emr-patient-box:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}
.emr-patient-box.active { border-color: var(--accent); background: var(--accent-soft); }
.box-head { display: flex; align-items: baseline; justify-content: space-between; gap: 8px; }
.box-head strong { font-size: 13px; }
.box-no { color: var(--muted); font: 600 10px/1.2 var(--font-mono); font-variant-numeric: tabular-nums; }
.box-line { color: var(--muted); font-size: 11px; line-height: 1.5; }
.box-tags { display: flex; flex-wrap: wrap; gap: 6px; }
.box-latest {
  display: grid; gap: 3px; padding-top: 6px; border-top: 1px dashed var(--border);
  color: var(--fg); font-size: 11px; line-height: 1.5;
}
.box-latest-label { color: var(--accent); font-size: 10px; font-weight: 700; }
.box-latest-meta { color: var(--muted); }
.patient-detail { display: grid; gap: 12px; }
.timeline-error { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; }
.emr-page :deep(.el-button:focus-visible) {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}
@media (max-width: 720px) {
  .emr-header { padding: 14px; align-items: flex-start; }
  .card { padding: 14px; }
  .section-head-tools { width: 100%; justify-content: flex-start; }
  .patient-search-input { width: 100%; }
  .patient-box-grid { grid-template-columns: 1fr; }
  .record-meta { flex-direction: column; }
  .action-bar { gap: 6px; }
  .action-spacer { display: none; }
}
@media (prefers-reduced-motion: reduce) {
  .emr-patient-box { transition: none; }
  .emr-patient-box:hover,
  .emr-patient-box:active { transform: none; }
}
</style>
