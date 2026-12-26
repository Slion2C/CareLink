import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { displayName, labelOf, todayInShanghai } from '@/utils/labels'
import { useRouter } from 'vue-router'
import AppShell from '@/components/AppShell.vue'
import PhysicalExamEditor from '@/components/consultation/PhysicalExamEditor.vue'
import EmrFullRecordDrawer from '@/components/emr/EmrFullRecordDrawer.vue'
import {
  isConsultationReadonly,
  templatesForConsultationTrack,
  useConsultations,
  validateConsultationForAi,
  type ConsultationEncounterOption,
} from '@/composables/useConsultations'
import { useEmrFullViewer } from '@/composables/useEmrFullViewer'
import { safeMessage } from '@/composables/clinicalAsync'
import { toUserErrorMessage } from '@/utils/userErrorMessage'
import { useAuthStore } from '@/stores/auth'

export function formatConsultationEncounterOption(item: ConsultationEncounterOption): string {
  return [displayName(item.patientName), item.inpatientNo, item.admissionDiagnosisName?.trim()]
    .filter(Boolean)
    .join(' · ')
}

export function formatConsultationHistoryTitle(
  record: { title?: string | null; recordType?: string | null } | null | undefined,
): string {
  const rawTitle = record?.title?.trim()
  if (rawTitle && !/^[A-Z][A-Z0-9_]*$/.test(rawTitle)) {
    return rawTitle
  }
  const translated = labelOf(rawTitle || record?.recordType)
  return translated === '未知状态' || translated === '—' ? '历史病历' : translated
}

export function useConsultationView() {
const router = useRouter()
const auth = useAuthStore()
const page = useConsultations()
const fullViewer = useEmrFullViewer()
const pageTitle = computed(() => {
  if (auth.isOutpatientWorkspace) return '门诊问病'
  if (auth.isInpatientWorkspace) return '住院问病'
  return '医生问病'
})
const templateCode = ref('')
const recordDate = ref(todayInShanghai())
const missing = computed(() => validateConsultationForAi(page.form, page.category.value))
const readonly = computed(() => isConsultationReadonly(page.current.value?.status))
const visibleTemplates = computed(() => templatesForConsultationTrack(page.templates.value, page.category.value))
const linkedRecordId = computed(() =>
  page.generation.value?.recordId || page.current.value?.emrRecordId || null)
const latestHistoryRecord = computed(() => page.historyRecords.value[0] ?? null)
const selectedHistoryRecord = computed(() => {
  const records = page.historyRecords.value
  if (records.length === 0) {
    return null
  }
  return records.find((record) => record.recordId === page.selectedHistoryRecordId.value)
    ?? records[0]
})
const selectedEncounter = computed(() =>
  page.encounters.value.find((item) => item.encounterId === page.encounterId.value) ?? null)
const patientDisplayName = computed(() =>
  selectedEncounter.value ? displayName(selectedEncounter.value.patientName) : '')
const patientAvatarText = computed(() => {
  const n = selectedEncounter.value?.patientName?.trim()
  return n ? n.slice(0, 1) : '患'
})
const encounterOptionLabel = formatConsultationEncounterOption
const historyRecordTitle = formatConsultationHistoryTitle

function pastHistoryModeLabel(mode: string | null | undefined): string {
  return mode === 'AI_FUNCTION_CALLING' ? 'AI Function Calling 总结' : '规则提取（本地降级）'
}

function detailTierLabel(tier: string | null | undefined): string {
  if (tier === 'DETAILED') return '最近·详'
  if (tier === 'SUMMARY') return '近期·中'
  if (tier === 'BRIEF') return '早期·简'
  return ''
}

const statusTone = computed(() => {
  if (readonly.value) return 'warning'
  if (page.generation.value) return 'accent'
  if (page.saving.value) return 'saving'
  return 'info'
})

const statusText = computed(() => {
  if (readonly.value) return '问诊已签名锁定，请到电子病历修订新版本。'
  if (page.saving.value) return '保存中，请稍候…'
  if (page.generation.value) {
    const task = page.generation.value
    return `AI 病历生成中：${labelOf(task.status)} ${task.progressPercent ?? ''}%`
  }
  if (page.current.value) {
    return `问诊已加载（${labelOf(page.current.value.status)}），可继续编辑或生成 AI 病历`
  }
  return '编辑中 — 请填写以下问诊项目'
})

const contextSummary = computed(() => {
  const current = page.current.value
  if (page.category.value === 'INPATIENT') {
    const enc = selectedEncounter.value
    if (!enc) return '请先选择患者'
    const diagnosis = enc.admissionDiagnosisName?.trim()
    const linked = current?.emrRecordId ? ' · 已关联病历' : ''
    return `住院号 ${enc.inpatientNo}${diagnosis ? ` · ${diagnosis}` : ''}${linked}`
  }
  const id = page.registrationId.value.trim()
  if (!id) return '请填写或选择挂号单'
  return current?.emrRecordId ? `挂号单 ${id} · 已关联病历` : `挂号单 ${id}`
})

watch(visibleTemplates, (list) => {
  if (!list.some((item) => item.code === templateCode.value)) {
    templateCode.value = list[0]?.code ?? ''
  }
})

watch([
  () => page.category.value,
  () => page.encounterId.value,
  () => page.registrationId.value,
], () => {
  fullViewer.reset()
}, { flush: 'sync' })

onMounted(async () => {
  try {
    await page.loadLookups()
    templateCode.value = visibleTemplates.value[0]?.code ?? ''
    if (page.encounterId.value) {
      await reload()
    }
  } catch (error) {
    safeMessage('error', toUserErrorMessage(error, '问诊选项加载失败'))
  }
})

onUnmounted(() => {
  fullViewer.dispose()
})

async function reload() {
  try {
    await page.load()
    await page.loadHistoryTimeline()
    if (page.category.value !== 'INPATIENT'
        && !readonly.value
        && page.form.pastHistory.trim() === '') {
      await page.extractPastHistory({ silent: true })
    }
  } catch (error) {
    safeMessage('error', toUserErrorMessage(error, '问诊加载失败'))
  }
}

async function retryExtractPastHistory() {
  if (readonly.value) {
    return
  }
  await page.extractPastHistory()
}

function openFullRecord(recordId: string | null | undefined) {
  if (!recordId) {
    return
  }
  void fullViewer.openRecord(recordId)
}

function editFullRecord() {
  const record = fullViewer.record.value
  if (!record) {
    return
  }
  fullViewer.close()
  void router.push({
    path: '/emr',
    query: {
      category: record.emrCategory || page.category.value,
      encounterId: record.encounterId ?? '',
      registrationId: record.registrationId ?? '',
      recordId: record.recordId,
    },
  })
}

function applyPastHistoryDraft(mode: 'append' | 'replace') {
  page.applyPastHistoryDraft(mode)
}

function undoPastHistoryApply() {
  page.undoPastHistoryApply()
}

function openEmr() {
  const current = page.current.value
  if (!current?.emrRecordId) {
    return
  }
  void router.push({
    path: '/emr',
    query: {
      category: current.emrCategory,
      encounterId: current.encounterId ?? '',
      registrationId: current.registrationId ?? '',
      recordId: current.emrRecordId,
    },
  })
}

function generate() {
  const selected = visibleTemplates.value.find((item) => item.code === templateCode.value)
  if (!selected) {
    safeMessage('warning', '请选择与当前轨道匹配的模板')
    return
  }
  void page.saveAndGenerate(selected.code, selected.recordType, recordDate.value)
}

function goOutpatientStation() {
  void router.push('/outpatient')
}

  return { router, auth, page, fullViewer, pageTitle, templateCode, recordDate, missing, readonly, visibleTemplates, linkedRecordId, latestHistoryRecord, selectedHistoryRecord, selectedEncounter, patientDisplayName, patientAvatarText, encounterOptionLabel, historyRecordTitle, pastHistoryModeLabel, detailTierLabel, statusTone, statusText, contextSummary, reload, retryExtractPastHistory, openFullRecord, editFullRecord, applyPastHistoryDraft, undoPastHistoryApply, openEmr, generate, goOutpatientStation }
}
