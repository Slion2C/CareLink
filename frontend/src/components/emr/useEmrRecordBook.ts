import { allergySeverityLabel, allergyTypeLabel, fmtDateTime, labelOf } from '@/utils/labels'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import type { EmrTimelineItem } from '@/api/emr'
import {
  allergyStatusLabel,
  clampEmrBookPage,
  emrCategoryLabel,
  recordStatusLabel,
  type EmrBookPage,
} from './emrPatientTimeline'
import type { EmrRecordBookEmits, EmrRecordBookProps } from './emrRecordBookContext'
import { resolveEmrRecordIssues } from './emrRecordIssues'

export function useEmrRecordBook(props: EmrRecordBookProps, emit: EmrRecordBookEmits) {
const currentIndex = computed(() => clampEmrBookPage(props.pageIndex, props.pages.length))
const totalPages = computed(() => props.pages.length)
const currentPage = computed(() => props.pages[currentIndex.value] ?? null)
const currentItem = computed<EmrTimelineItem | null>(() => (
  currentPage.value?.kind === 'RECORD' ? currentPage.value.item : null
))
const turnDirection = ref<'next' | 'prev'>('next')

interface TocAlert {
  danger: boolean
  label: string
}

/**
 * 目录页签红色预警（优先级：退回待改 > 已超时 > 待审签）：
 * - 质控退回：status === 'RETURNED_QC' 或 reviewStage === 'RETURNED_QC'（后端退回样本常保持 status=DRAFT）；
 * - 超时缺陷：未签/未归档（非 SIGNED/ARCHIVED）且 qcStatus === 'OVERDUE'；
 * - 待审签：PENDING_SIGN 且当前角色具备审签权限；
 * - 第 1 页：过敏史未核实 / 未获取。
 */
function isReturnedQcRecord(record: { status?: string | null; reviewStage?: string | null }): boolean {
  return record.status === 'RETURNED_QC' || record.reviewStage === 'RETURNED_QC'
}

function resolveTocAlert(page: EmrBookPage): TocAlert {
  if (page.kind === 'PROFILE') {
    if (props.allergyProfile?.allergyStatus === 'UNKNOWN') {
      return { danger: true, label: '未核实' }
    }
    if (props.allergyError) {
      return { danger: true, label: '未获取' }
    }
    return { danger: false, label: '' }
  }
  const record = page.item?.record
  if (!record) {
    return { danger: false, label: '' }
  }
  if (isReturnedQcRecord(record)) {
    return { danger: true, label: '退回待改' }
  }
  const finalized = record.status === 'SIGNED' || record.status === 'ARCHIVED'
  if (!finalized && record.qcStatus === 'OVERDUE') {
    return { danger: true, label: '已超时' }
  }
  if (record.status === 'PENDING_SIGN' && props.highlightPendingSign) {
    return { danger: true, label: '待审签' }
  }
  if ((page.item?.unresolvedConflictCount ?? 0) > 0) {
    return { danger: true, label: '有冲突' }
  }
  // 与正文问题清单同源：即将超时/待补充章节等也标红，避免目录看不出问题页
  const issues = resolveEmrRecordIssues(page.item, { highlightPendingSign: props.highlightPendingSign })
  if (issues.length > 0) {
    const labels: Record<string, string> = {
      OVERDUE: '已超时', WARNING: '即将超时', CONFLICT: '有冲突',
      PENDING_SIGN: '待审签', EMPTY_SECTIONS: '待补充',
    }
    return { danger: true, label: labels[issues[0].kind] ?? '有问题' }
  }
  return { danger: false, label: '' }
}

const tocAlerts = computed<TocAlert[]>(() => props.pages.map((page) => resolveTocAlert(page)))

const tocSecondaryAlerts = computed<string[]>(() => props.pages.map((page) => {
  const count = page.kind === 'RECORD' ? (page.item?.unresolvedConflictCount ?? 0) : 0
  if (count <= 0) {
    return ''
  }
  const primary = resolveTocAlert(page)
  return primary.label === '有冲突' ? '' : `冲突 ${count}`
}))

const currentRecordIssues = computed(() => resolveEmrRecordIssues(currentItem.value, {
  highlightPendingSign: props.highlightPendingSign,
}))

/** 当前病历页若为质控退回且带退回原因，则正文顶部醒目展示原因（仅退回，不用于普通超时）。 */
const currentQcReturnReason = computed(() => {
  const record = currentItem.value?.record
  if (!record || !isReturnedQcRecord(record)) {
    return ''
  }
  return String(record.qcReturnReason ?? '').trim()
})

const pendingAllergyItems = computed(() => (
  (props.allergyProfile?.items ?? []).filter((item) => item.status === 'PENDING')
))

/** 与后端 ALG-02（登记，临床含护理）/ ALG-03（复核，仅医生）权限边界对齐；旧调用仅传 canReviewAllergy 时回退兜底。 */
const allowCreateAllergy = computed(() => Boolean(props.canCreateAllergy ?? props.canReviewAllergy))
const allowConfirmAllergy = computed(() => Boolean(props.canConfirmAllergy ?? props.canReviewAllergy))

/**
 * 「确认无已知过敏」仅在 UNKNOWN 且不存在 PENDING / CONFIRMED 过敏条目时展示：
 * 后端 ALG-03 NONE_KNOWN 要求无待核或已确认条目，否则必返回 409。
 */
const showConfirmNoneKnown = computed(() => (
  allowConfirmAllergy.value
  && props.allergyProfile?.allergyStatus === 'UNKNOWN'
  && pendingAllergyItems.value.length === 0
  && !(props.allergyProfile?.items ?? []).some((item) => item.status === 'CONFIRMED')
))

const allergyFormOpen = ref(false)
const allergyForm = reactive({
  allergenName: '',
  allergyType: 'DRUG',
  severity: 'MODERATE',
  reaction: '',
})
const allergyFormError = ref('')

function toggleAllergyForm() {
  allergyFormOpen.value = !allergyFormOpen.value
  allergyFormError.value = ''
}

function closeAllergyForm() {
  allergyFormOpen.value = false
  allergyFormError.value = ''
}

function resetAllergyForm() {
  allergyForm.allergenName = ''
  allergyForm.allergyType = 'DRUG'
  allergyForm.severity = 'MODERATE'
  allergyForm.reaction = ''
  allergyFormError.value = ''
  allergyFormOpen.value = false
}

function submitAllergyForm() {
  const allergenName = allergyForm.allergenName.trim()
  if (!allergenName) {
    allergyFormError.value = '请填写过敏原名称'
    return
  }
  allergyFormError.value = ''
  emit('create-allergy', {
    allergenName,
    allergyType: allergyForm.allergyType || 'DRUG',
    severity: allergyForm.severity || 'MODERATE',
    reaction: allergyForm.reaction.trim(),
  })
}

watch(() => props.patient.patientId, () => {
  resetAllergyForm()
})

watch(allowCreateAllergy, (allowed) => {
  if (!allowed) {
    closeAllergyForm()
  }
})

let locatedFocusKey = ''

/**
 * AI 直达定位：focusRecordId 非空且当前 pages 中命中对应病历时翻到该页。
 * 同一 focus + 患者只主动定位一次，用户手动翻页或普通刷新后不再强行拉回；
 * 新的 focusRecordId 到达或切换患者后允许重新定位。
 */
function locateFocusedRecord() {
  const focusRecordId = String(props.focusRecordId ?? '').trim()
  if (!focusRecordId) {
    locatedFocusKey = ''
    return
  }
  const contextKey = `${props.patient.patientId}:${focusRecordId}`
  if (locatedFocusKey === contextKey) {
    return
  }
  const targetIndex = props.pages.findIndex(
    (page) => page.kind === 'RECORD' && page.item?.record.recordId === focusRecordId,
  )
  if (targetIndex < 0) {
    return
  }
  locatedFocusKey = contextKey
  if (targetIndex !== currentIndex.value) {
    goTo(targetIndex)
  }
}

watch(
  () => [props.focusRecordId, props.patient.patientId] as const,
  () => {
    locatedFocusKey = ''
  },
  { flush: 'sync' },
)

watch(
  () => [props.focusRecordId, props.patient.patientId, props.pages] as const,
  () => {
    locateFocusedRecord()
  },
  { flush: 'post' },
)

onMounted(() => {
  locateFocusedRecord()
})


function goTo(index: number) {
  const target = clampEmrBookPage(index, props.pages.length)
  if (target === currentIndex.value) {
    return
  }
  turnDirection.value = target > currentIndex.value ? 'next' : 'prev'
  emit('update:pageIndex', target)
}

function prevPage() {
  if (currentIndex.value <= 0) {
    return
  }
  goTo(currentIndex.value - 1)
}

function nextPage() {
  if (currentIndex.value >= totalPages.value - 1) {
    return
  }
  goTo(currentIndex.value + 1)
}

function handleKeydown(event: KeyboardEvent) {
  if (event.key === 'ArrowLeft') {
    event.preventDefault()
    prevPage()
  } else if (event.key === 'ArrowRight') {
    event.preventDefault()
    nextPage()
  }
}

  return {
    allergySeverityLabel, allergyTypeLabel, allergyStatusLabel, fmtDateTime, labelOf, emrCategoryLabel, recordStatusLabel,
    currentIndex, totalPages, currentPage, currentItem, turnDirection, tocAlerts, tocSecondaryAlerts,
    currentRecordIssues, currentQcReturnReason, pendingAllergyItems, allowCreateAllergy, allowConfirmAllergy,
    showConfirmNoneKnown, allergyFormOpen, allergyForm, allergyFormError, toggleAllergyForm,
    closeAllergyForm, resetAllergyForm, submitAllergyForm, goTo, prevPage, nextPage, handleKeydown,
  }
}
