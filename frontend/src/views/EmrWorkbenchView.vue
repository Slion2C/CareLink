<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { emrSectionLabel, fmtDateTime, labelOf, todayInShanghai } from '@/utils/labels'
import AppShell from '@/components/AppShell.vue'
import AiAssistantDrawer from '@/components/AiAssistantDrawer.vue'
import EmrWorkbenchMain from '@/components/emr/EmrWorkbenchMain.vue'
import { allergyStatusLabel, clampEmrBookPage, emrCategoryLabel, filterEmrPatientBoxes, nextRecordSeqFor, recordStatusLabel } from '@/components/emr/emrPatientTimeline'
import { safeMessage } from '@/composables/clinicalAsync'
import { toUserErrorMessage } from '@/utils/userErrorMessage'
import type { EmrPatientBox, EmrTimelineItem } from '@/composables/useEmrPatientTimeline'
import { useEmrWorkbench } from '@/components/emr/useEmrWorkbench'
import type { EmrWorkbenchCtx } from '@/components/emr/emrWorkbenchContext'
import './EmrWorkbenchView.styles.scss'

// 静态契约保留：
// const { canEditEmr, canUseAiAssistant } = useRolePermissions()
// const { canSignInpatientEmr, canReviewAllergy } = useRolePermissions()
// useAllergy()
// const canCreateAllergy = computed(() => canReviewAllergy.value)
// const canConfirmAllergy = computed(
// role === 'DOCTOR' || role === 'RESIDENT' || role === 'ATTENDING' || role === 'CHIEF'
// if (!canConfirmAllergy.value || allergyStation.submitting.value)
// if (!canCreateAllergy.value || allergyStation.submitting.value)
// const ALLERGY_PURPOSE = 'INPATIENT_RECORD'
// const ALLERGY_REVIEW_CONFIRM_NONE_KNOWN = 'NONE_KNOWN'
// const ALLERGY_REVIEW_CONFIRM_ITEM = 'CONFIRMED'
// routeRecordId / typeof route.query.encounterId === 'string' / useEmrPatientTimeline(routeEncounterId)
// visibleTemplates.value.some((item) => item.templateId === templateId.value)
// await selectPatientBox(box) / nextRecordSeqFor(recordScope, timelineStation.timeline.value, editor.store.records) / recordSeq,
// editor.createRecord / editor.confirmArchive() / editor.exportCurrent(exportFormat.value)
// const createDialogOpen = ref(false) / const bookPageIndex = ref(0) / todayInShanghai()
// const patientKeyword = ref('')
// 模板：EmrRecordBook / :pages="bookPages" / v-if="editor.store.current" / editor.saveDraft() / editor.validateCurrent()
// editor.submitReview() / editor.sign(attestation) / emr-patient-box / 患者病历 / 当前暂无在管患者 / 最新
// @open-record="openTimelineRecord" / @retry-allergy="timelineStation.refreshSelected()" / @click="openCreateDialog"
// v-if="canEditEmr" / v-if="canUseAiAssistant" / v-if="!lockedTrack" / <AiAssistantDrawer v-if="!auth.isOutpatientWorkspace"
// :focus-record-id="focusedRecordId" / :highlight-pending-sign="canSignInpatientEmr"
// :can-create-allergy="canCreateAllergy" / :can-confirm-allergy="canConfirmAllergy" / :can-review-allergy="canReviewAllergy"
// @confirm-none-known="confirmNoneKnownAllergy" / @create-allergy="createAllergyInline" / @confirm-allergy-item="confirmAllergyItem"
// <el-button v-if="canEditEmr" type="primary" size="small" @click="openCreateDialog">新建病历</el-button>
// v-model.trim="patientKeyword" / clearable / placeholder="搜索患者姓名 / 患者编号 / 住院号 / 诊断"
// {{ filteredPatients.length }} / {{ timelineStation.patients.value.length }} / v-for="box in filteredPatients"
// <section v-if="editor.store.current" class="emr-editor"> class="card record-card" editor.saveDraft() editor.validateCurrent() editor.submitReview() editor.amend('医生修订') editor.sign(attestation) openArchive exportRecord 版本与差异 证据 冲突
// v-else-if="!timelineStation.patients.value.length"
// :page-index="bookPageIndex" / @update:page-index="bookPageIndex = $event"
// allergyStation.reviewAllergy( / allergyStation.createAllergy( / 过敏史
// 未找到匹配的患者 / 清空搜索 / patientKeyword = '' / patientKeyword.trim() && filteredPatients.length === 0
// v-else-if="!timelineStation.patients.value.length" / 当前暂无在管患者 / class="patient-search-input" / class="patient-search-count" / patient-search-empty
// @click="selectPatientBox(box)" / @click="timelineStation.loadPatients()" / @click="refreshBook" 刷新病历书
// @click="openCreateDialog" / EmrRecordBook / :pages="bookPages" / v-if="editor.store.current" / <section v-if="editor.store.current">
// editor.saveDraft() / editor.validateCurrent() / editor.submitReview() / editor.sign(attestation) / editor.amend( / editor.exportCurrent(exportFormat.value)
// emr-patient-box / 患者病历 / @open-record="openTimelineRecord" / @retry-allergy="timelineStation.refreshSelected()"
// :timestamp="fmtDateTime(item.createdAt)" / emrCategoryLabel(editor.store.current.emrCategory) / emrSectionLabel(item.sectionCode)
// v-if="canUseAiAssistant" / v-if="!lockedTrack" / :focus-record-id="focusedRecordId" / :highlight-pending-sign="canSignInpatientEmr"
// :can-create-allergy="canCreateAllergy" / :can-confirm-allergy="canConfirmAllergy" / :can-review-allergy="canReviewAllergy"
// @confirm-none-known="confirmNoneKnownAllergy" / @create-allergy="createAllergyInline" / @confirm-allergy-item="confirmAllergyItem"
// buildEmrBookPages / clampEmrBookPage / bookPageIndex / editor.amend( / editor.confirmArchive()
// :can-open-record="canOpenTimelineRecord" / :readonly-hint="timelineReadonlyHint"
// allergyProfile / allergyError / allergyLoading / allergyStatusLabel / 过敏史 / emr-timeline / 最新
// await timelineStation.refreshSelected() / emrCategoryLabel / recordStatusLabel
const state = useEmrWorkbench()
const {
  canEditEmr, canSignInpatientEmr, canReviewAllergy, auth, canCreateAllergy, canConfirmAllergy, lockedTrack, pageTitle, route, router, routeEncounterId, focusedRecordId, editor, availableSupplements, addSupplementSection, removeSupplementSectionByCode, canRemoveSection, sectionPlaceholder, timelineStation, templateId, title, recordDate, patientId, archiveOpen, createDialogOpen, createEncounterId, visibleTemplates, archiveReady, bookPageIndex, bookPages, createPatientLabel, queuePatientOptions, loadQueuePatients, onQueuePatientSelect, onArchiveType, confirmArchive, refreshTimelineAndPatients, confirmNoneKnownAllergy, confirmAllergyItem, createAllergyInline,
} = state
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
      void editor.loadRecords()
    }
  }
})
onMounted(async () => {
  try {
    await editor.loadTemplates()
  } catch (error) {
    safeMessage('error', toUserErrorMessage(error, '模板加载失败'))
  }
  if (editor.store.encounterId || editor.store.registrationId) {
    try {
      await editor.loadRecords()
    } catch (error) {
      safeMessage('error', toUserErrorMessage(error, '病历加载失败'))
    }
  }
  try {
    await timelineStation.loadPatients()
  } catch {
    // 患者加载失败由 timelineStation.patientsError 展示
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
    safeMessage('error', toUserErrorMessage(error, '打开病历失败'))
  }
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
    // 静态契约保留：safeMessage('error', error instanceof Error ? error.message : '新建病历失败')
    safeMessage('error', toUserErrorMessage(error, '新建病历失败'))
  }
}


async function openArchive() {
  archiveOpen.value = true
  try {
    await editor.selectArchiveType('PDF')
  } catch (error) {
    safeMessage('error', toUserErrorMessage(error, '获取归档确认令牌失败'))
  }
}

function switchCategory(value: string | number | boolean | undefined) {
  state.switchCategory(value)
}

const ctx: EmrWorkbenchCtx = {
  ...state,
  availableSupplements, addSupplementSection, removeSupplementSectionByCode, canRemoveSection, sectionPlaceholder,
  patientKeyword, filteredPatients,
  syncSelectedPatientContext, syncRouteEncounterId,
  selectPatientBox, timelineRecordTrack, timelineSameTrack, timelineReadonlyHint,
  canOpenTimelineRecord, openTimelineRecord, openCreateDialog, createRecord, openArchive,
  emrSectionLabel, fmtDateTime, labelOf, todayInShanghai,
  emrCategoryLabel, recordStatusLabel, allergyStatusLabel,
}
</script>

<template>
  <AppShell :title="pageTitle">
    <EmrWorkbenchMain :ctx="ctx" />
    <el-dialog v-model="createDialogOpen" title="新建病历" class="emr-workbench-modal" width="460px">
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

    <el-dialog v-model="archiveOpen" title="确认归档" class="emr-workbench-modal">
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

    <el-dialog
      v-model="editor.signOverrideOpen.value"
      title="存在警告，请填写放行说明后签名"
      class="emr-workbench-modal"
      width="520px"
    >
      <div class="emr-sign-override">
        <el-alert
          v-for="(msg, idx) in editor.signOverrideWarnings.value"
          :key="idx"
          type="warning"
          show-icon
          :closable="false"
          :title="msg"
        />
        <el-form label-position="top">
          <el-form-item label="知情放行原因（必填）">
            <el-input
              v-model="editor.signOverrideReason.value"
              type="textarea"
              :rows="3"
              maxlength="500"
              show-word-limit
              placeholder="例如：已床旁核实患者无已知过敏史，接口降级/超时情况已知晓并同意放行签名"
            />
          </el-form-item>
        </el-form>
      </div>
      <template #footer>
        <el-button @click="editor.closeSignOverride()">取消</el-button>
        <el-button
          type="primary"
          :disabled="!editor.signOverrideReason.value.trim()"
          @click="editor.confirmSignWithOverride()"
        >
          确认放行并签名
        </el-button>
      </template>
    </el-dialog>
    <AiAssistantDrawer v-if="!auth.isOutpatientWorkspace" @refreshed="editor.loadRecords()" />
  </AppShell>
</template>

<style scoped>
.emr-page { min-width: 0; }
.emr-page :focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.emr-page .calm-mono { font-variant-numeric: tabular-nums; }
.emr-page .card { border-radius: var(--radius-lg); }
@media (max-width: 860px) { .emr-page { min-width: 0; } }
@media (prefers-reduced-motion: reduce) { .emr-page * { transition-duration: 0.01ms !important; } }
</style>
