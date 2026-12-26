import { computed, onUnmounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useAuthStore } from '../stores/auth'
import * as consultationApi from '../api/consultations'
import type { ConsultationForm, ConsultationView } from '../api/consultations'
import { ApiError } from '../api/client'
import { InpatientErrorCode } from '../types/api'
import * as aiApi from '../api/ai'
import type {
  EmrHistorySourceItem,
  EmrHistoryToolPayload,
  EmrHistoryToolRequestBody,
  GenerationTask,
} from '../api/ai'
import { fetchEncounters, PATIENT_LIST_PAGE_SIZE } from '../api/encounters'
import { fetchEmrTemplates, type EmrTemplate } from '../api/emr'
import {
  asyncScopeAllows,
  createAsyncScope,
  disposeAsyncScope,
  nextAsyncToken,
  polledEmrLocation,
  runCancelGeneration,
  safeMessage,
  templatesForConsultationTrack,
  toErrorMessage,
} from './clinicalAsync'
import { invalidVitalMessages } from '../utils/physicalExam'
import { emptyWriteKey, resetWriteKey, stableWriteKey, type WriteKeyBag } from '../utils/stableWriteKey'
import {
  normalizeConsultationHistory,
  type ConsultationHistoryRecord,
} from '../components/consultation/consultationHistory'

const AI_FIELDS: Array<[keyof ConsultationForm, string]> = [
  ['chiefComplaint', '主诉'],
  ['presentIllness', '现病史'],
  ['pastHistory', '既往史'],
  ['initialDiagnosis', '初步诊断'],
]

const INPATIENT_AI_FIELDS: Array<[keyof ConsultationForm, string]> = [
  ['chiefComplaint', '病情变化'],
  ['presentIllness', '病情变化经过'],
  ['initialDiagnosis', '目前诊断'],
]

export type ConsultationTrack = 'INPATIENT' | 'OUTPATIENT'

export function validateConsultationForAi(
  form: ConsultationForm,
  category: ConsultationTrack = 'OUTPATIENT',
): string[] {
  const fields = category === 'INPATIENT' ? INPATIENT_AI_FIELDS : AI_FIELDS
  return fields.filter(([key]) => form[key].trim().length === 0).map(([, label]) => label)
}

export function isConsultationReadonly(status: string | null | undefined): boolean {
  return status === 'RECORD_SIGNED'
}

export { templatesForConsultationTrack }

export interface ConsultationEncounterOption {
  encounterId: string
  inpatientNo: string
  patientId?: string | null
  patientName?: string | null
  admissionDiagnosisName?: string | null
}

export type PastHistoryAppliedMode = 'AUTO' | 'APPEND' | 'REPLACE' | 'PREVIEW' | 'EMPTY'

export interface PastHistoryTrace {
  toolName: string
  toolCallId: string | null
  synthesisMode: string
  modelVersion: string | null
  degradedReason: string | null
  suggestedPastHistory: string
  sources: EmrHistorySourceItem[]
  warnings: string[]
  allergyStatus: string | null
  appliedMode: PastHistoryAppliedMode
  previousPastHistory: string | null
}

const POLL_LIMIT = 30
const POLL_MS = 1000

function isNotFoundConsultationError(error: unknown): boolean {
  if (error instanceof ApiError) {
    if (error.code === InpatientErrorCode.NOT_FOUND || error.code === 404 || error.code === 50004) {
      return true
    }
    return /(?:^|[^0-9])404(?:[^0-9]|$)|NOT_FOUND/i.test(error.message)
  }
  return error instanceof Error && /(?:^|[^0-9])404(?:[^0-9]|$)|NOT_FOUND/i.test(error.message)
}

export function useConsultations() {
  const router = useRouter()
  const auth = useAuthStore()
  const lockedTrack = computed<'INPATIENT' | 'OUTPATIENT' | null>(() => {
    if (auth.isOutpatientWorkspace) return 'OUTPATIENT'
    if (auth.isInpatientWorkspace) return 'INPATIENT'
    return null
  })
  const category = ref<'INPATIENT' | 'OUTPATIENT'>(lockedTrack.value ?? 'INPATIENT')
  const encounterId = ref('')
  const registrationId = ref('')
  const current = ref<ConsultationView | null>(null)
  const generation = ref<GenerationTask | null>(null)
  const encounters = ref<ConsultationEncounterOption[]>([])
  const templates = ref<EmrTemplate[]>([])
  const loading = ref(false)
  const saving = ref(false)
  const extractingPastHistory = ref(false)
  const pastHistoryTrace = ref<PastHistoryTrace | null>(null)
  const pastHistoryError = ref('')
  const historyRecords = ref<ConsultationHistoryRecord[]>([])
  const historyLoading = ref(false)
  const historyError = ref('')
  const selectedHistoryRecordId = ref('')
  const errorMessage = ref('')
  const form = reactive<ConsultationForm>({
    chiefComplaint: '',
    presentIllness: '',
    pastHistory: '',
    physicalExam: '',
    initialDiagnosis: '',
    note: '',
  })
  const saveBag: WriteKeyBag = emptyWriteKey()
  const generateBag: WriteKeyBag = emptyWriteKey()
  const cancelBag: WriteKeyBag = emptyWriteKey()
  const pastHistoryWriteBag: WriteKeyBag = emptyWriteKey()
  const historyWriteBag: WriteKeyBag = emptyWriteKey()
  const requests = createAsyncScope()
  const polls = createAsyncScope()
  const lookups = createAsyncScope()
  const pastHistoryScope = createAsyncScope()
  const historyScope = createAsyncScope()
  let pollTimer: ReturnType<typeof setTimeout> | null = null

  function scopeId(): string {
    return category.value === 'INPATIENT' ? encounterId.value.trim() : registrationId.value.trim()
  }

  function clearHistoryState() {
    nextAsyncToken(historyScope)
    resetWriteKey(historyWriteBag)
    historyRecords.value = []
    selectedHistoryRecordId.value = ''
    historyError.value = ''
    historyLoading.value = false
  }

  function clearTimer() {
    if (pollTimer != null) {
      clearTimeout(pollTimer)
      pollTimer = null
    }
  }

  function fail(message: string) {
    errorMessage.value = message
    safeMessage('error', message)
  }

  function invalidateRequests(): number {
    const token = nextAsyncToken(requests)
    nextAsyncToken(pastHistoryScope)
    loading.value = false
    saving.value = false
    extractingPastHistory.value = false
    pastHistoryTrace.value = null
    pastHistoryError.value = ''
    return token
  }

  // 工作站会话锁定问诊轨道，忽略用户/外部对 category 的越轨修改。
  watch(lockedTrack, (track) => {
    if (track && category.value !== track) {
      category.value = track
    }
  }, { flush: 'sync' })
  watch(category, (value) => {
    const locked = lockedTrack.value
    if (locked && value !== locked) {
      category.value = locked
    }
  }, { flush: 'sync' })

  // flush sync：模型先变、@change 再 load。同步失效旧轮询，避免预刷新把刚发出的 load 作废。
  watch([category, encounterId, registrationId], () => {
    invalidateRequests()
    nextAsyncToken(polls)
    clearHistoryState()
    clearTimer()
  }, { flush: 'sync' })

  onUnmounted(() => {
    disposeAsyncScope(requests)
    disposeAsyncScope(polls)
    disposeAsyncScope(lookups)
    disposeAsyncScope(pastHistoryScope)
    disposeAsyncScope(historyScope)
    loading.value = false
    saving.value = false
    extractingPastHistory.value = false
    historyLoading.value = false
    pastHistoryTrace.value = null
    pastHistoryError.value = ''
    clearTimer()
  })

  function applyView(view: ConsultationView | null) {
    current.value = view
    form.chiefComplaint = view?.chiefComplaint ?? ''
    form.presentIllness = view?.presentIllness ?? ''
    form.pastHistory = view?.pastHistory ?? ''
    form.physicalExam = view?.physicalExam ?? ''
    form.initialDiagnosis = view?.initialDiagnosis ?? ''
    form.note = view?.note ?? ''
  }

  async function loadLookups() {
    const token = nextAsyncToken(lookups)
    try {
      let encounterOptions: ConsultationEncounterOption[] = []
      const needEncounters = !auth.isOutpatientWorkspace && (lockedTrack.value ?? category.value) === 'INPATIENT'
      if (needEncounters) {
        const pageResult = await fetchEncounters({ status: 'IN_HOSPITAL', page: 1, size: PATIENT_LIST_PAGE_SIZE })
        if (!asyncScopeAllows(lookups, token, true)) {
          return
        }
        encounterOptions = pageResult.items.map((item) => ({
          encounterId: item.encounterId,
          inpatientNo: item.inpatientNo,
          patientId: item.patientId ?? null,
          patientName: item.patientName ?? null,
          admissionDiagnosisName: item.admissionDiagnosisName ?? null,
        }))
      }
      const templateRows = await fetchEmrTemplates()
      if (!asyncScopeAllows(lookups, token, true)) {
        return
      }
      encounters.value = encounterOptions
      // 只有一个在院患者时自动选中，省去每次手动选择
      if (!encounterId.value && encounterOptions.length === 1) {
        encounterId.value = encounterOptions[0].encounterId
      }
      templates.value = templateRows
    } catch (error) {
      if (!asyncScopeAllows(lookups, token, true)) {
        return
      }
      fail(toErrorMessage(error, '问诊选项加载失败'))
    }
  }

  async function load(options?: { silentNotFound?: boolean }) {
    const token = invalidateRequests()
    nextAsyncToken(polls)
    clearTimer()
    generation.value = null
    errorMessage.value = ''
    const track = category.value
    const id = scopeId()
    const alive = () => asyncScopeAllows(requests, token, category.value === track && scopeId() === id)
    if (!id) {
      if (alive()) {
        applyView(null)
      }
      return
    }
    loading.value = true
    try {
      const view = track === 'INPATIENT'
        ? await consultationApi.fetchInpatientConsultation(id)
        : await consultationApi.fetchOutpatientConsultation(id)
      if (!alive()) {
        return
      }
      applyView(view)
    } catch (error) {
      if (!alive()) {
        return
      }
      if (options?.silentNotFound && isNotFoundConsultationError(error)) {
        errorMessage.value = ''
        applyView(null)
        return
      }
      fail(toErrorMessage(error, '问诊加载失败'))
      applyView(null)
    } finally {
      if (asyncScopeAllows(requests, token, true)) {
        loading.value = false
      }
    }
  }

  function payload() {
    return {
      chiefComplaint: form.chiefComplaint.trim(),
      presentIllness: form.presentIllness.trim(),
      pastHistory: form.pastHistory.trim(),
      physicalExam: form.physicalExam.trim(),
      initialDiagnosis: form.initialDiagnosis.trim(),
      note: form.note.trim(),
      version: current.value?.version ?? 0,
    }
  }

  async function saveDraft(): Promise<ConsultationView | null> {
    const invalidVitals = invalidVitalMessages(form.physicalExam)
    if (invalidVitals.length > 0) {
      safeMessage('warning', invalidVitals[0])
      return null
    }
    if (!form.chiefComplaint.trim()) {
      safeMessage('warning', '主诉不能为空')
      return null
    }
    const id = scopeId()
    if (!id) {
      safeMessage('warning', category.value === 'INPATIENT' ? '请选择住院记录' : '请填写挂号单号')
      return null
    }
    const track = category.value
    const token = invalidateRequests()
    const body = payload()
    const key = stableWriteKey(saveBag, { category: track, id, ...body })
    saving.value = true
    errorMessage.value = ''
    try {
      const saved = track === 'INPATIENT'
        ? await consultationApi.saveInpatientConsultation(id, body, key)
        : await consultationApi.saveOutpatientConsultation(id, body, key)
      if (!asyncScopeAllows(requests, token, category.value === track && scopeId() === id)) {
        return null
      }
      resetWriteKey(saveBag)
      applyView(saved)
      safeMessage('success', '问诊草稿已保存')
      return saved
    } catch (error) {
      if (asyncScopeAllows(requests, token, category.value === track && scopeId() === id)) {
        fail(toErrorMessage(error, '保存失败'))
      }
      return null
    } finally {
      if (asyncScopeAllows(requests, token, true)) {
        saving.value = false
      }
    }
  }

  async function saveAndGenerate(templateCode: string, recordType: string, recordDate: string) {
    const missing = validateConsultationForAi(form, category.value)
    if (missing.length > 0) {
      safeMessage('warning', `生成前请补全：${missing.join('、')}`)
      return
    }
    const track = category.value
    const id = scopeId()
    const saved = await saveDraft()
    const token = requests.seq
    const alive = () => asyncScopeAllows(requests, token, category.value === track && scopeId() === id)
    if (!saved || !alive()) {
      return
    }
    const body = {
      recordType,
      templateCode,
      recordDate,
      instruction: form.chiefComplaint.trim(),
      existingRecordId: saved.emrRecordId ?? undefined,
    }
    const key = stableWriteKey(generateBag, { consultationId: saved.consultationId, ...body })
    try {
      const task = await aiApi.startConsultationGeneration(saved.consultationId, body, key)
      if (!alive()) {
        return
      }
      resetWriteKey(generateBag)
      generation.value = task
      poll(task.generationId, saved, track, id)
    } catch (error) {
      if (!alive()) {
        return
      }
      fail(toErrorMessage(error, '生成任务创建失败'))
    }
  }

  function poll(generationId: string, saved: ConsultationView, track: 'INPATIENT' | 'OUTPATIENT', id: string, attempt = 0) {
    clearTimer()
    const token = nextAsyncToken(polls)
    const alive = () => asyncScopeAllows(polls, token, category.value === track && scopeId() === id)
    pollTimer = setTimeout(async () => {
      if (!alive()) {
        return
      }
      try {
        const task = await aiApi.fetchGeneration(generationId)
        if (!alive()) {
          return
        }
        generation.value = task
        if (task.status === 'SUCCEEDED') {
          safeMessage('success', 'AI 病历草稿已生成')
          const location = polledEmrLocation(polls, token, category.value === track && scopeId() === id, saved, task)
          if (!location) {
            return
          }
          try {
            await router.push(location)
          } catch (error) {
            if (alive()) {
              fail(toErrorMessage(error, '打开病历失败'))
            }
          }
          return
        }
        if (task.status === 'FAILED' || task.status === 'CANCELLED' || attempt + 1 >= POLL_LIMIT) {
          if (task.status === 'FAILED') {
            fail(task.errorMessage || 'AI 生成失败')
          }
          return
        }
        if (!alive()) {
          return
        }
        poll(generationId, saved, track, id, attempt + 1)
      } catch (error) {
        if (!alive()) {
          return
        }
        fail(toErrorMessage(error, '生成进度查询失败'))
      }
    }, POLL_MS)
  }

  async function cancelGeneration() {
    const task = generation.value
    if (!task) {
      return
    }
    const token = invalidateRequests()
    nextAsyncToken(polls)
    clearTimer()
    const track = category.value
    const id = scopeId()
    const generationId = task.generationId
    await runCancelGeneration(generationId, {
      fetchTask: (currentId) => aiApi.fetchEmrGeneration(currentId),
      cancelTask: (currentId, version, key) => aiApi.cancelGeneration(currentId, version, key),
      nextKey: () => stableWriteKey(cancelBag, { action: 'cancel', generationId }),
      resetKey: () => resetWriteKey(cancelBag),
      stillCurrent: () => asyncScopeAllows(requests, token, category.value === track && scopeId() === id),
      applyTask: (next) => {
        generation.value = next
      },
      fail,
      stopPoll: clearTimer,
    })
  }

  async function extractPastHistory(options?: { patientId?: string; silent?: boolean }): Promise<PastHistoryTrace | null> {
    const silent = options?.silent === true
    if (silent && (isConsultationReadonly(current.value?.status) || form.pastHistory.trim().length > 0)) {
      return null
    }
    const track = category.value
    const id = track === 'INPATIENT' ? encounterId.value.trim() : registrationId.value.trim()
    if (!id) {
      if (!silent) {
        safeMessage('warning', track === 'INPATIENT' ? '请先选择住院记录' : '请先填写挂号单号')
      }
      return null
    }
    const cleanPatientId = (options?.patientId ?? '').trim()
    const args: {
      patientId?: string
      encounterId?: string
      registrationId?: string
      synthesizePastHistory: string
    } = {
      ...(cleanPatientId ? { patientId: cleanPatientId } : {}),
      synthesizePastHistory: 'true',
    }
    if (track === 'INPATIENT') {
      args.encounterId = id
    } else {
      args.registrationId = id
    }
    const body: EmrHistoryToolRequestBody = track === 'INPATIENT'
      ? { encounterId: id, args }
      : { args }
    const token = nextAsyncToken(pastHistoryScope)
    const alive = () => asyncScopeAllows(pastHistoryScope, token, category.value === track && scopeId() === id)
    extractingPastHistory.value = true
    pastHistoryTrace.value = null
    pastHistoryError.value = ''
    if (!silent) {
      errorMessage.value = ''
    }
    const key = stableWriteKey(pastHistoryWriteBag, {
      action: 'extractPastHistory',
      track,
      id,
      patientId: cleanPatientId,
    })
    try {
      const execution = await aiApi.executeEmrHistoryTool(body, key)
      if (!alive()) {
        return null
      }
      resetWriteKey(pastHistoryWriteBag)
      const payload = execution.result && typeof execution.result === 'object'
        ? execution.result as EmrHistoryToolPayload
        : {}
      const suggestion = (payload.suggestedPastHistory ?? '').trim()
      const previous = form.pastHistory
      let appliedMode: PastHistoryAppliedMode = 'EMPTY'
      let previousPastHistory: string | null = null
      if (!suggestion) {
        appliedMode = 'EMPTY'
      } else if (!previous.trim()) {
        previousPastHistory = previous
        form.pastHistory = suggestion
        appliedMode = 'AUTO'
      } else {
        previousPastHistory = previous
        appliedMode = 'PREVIEW'
      }
      const trace: PastHistoryTrace = {
        toolName: execution.toolName || 'get_emr_history',
        toolCallId: execution.toolCallId ?? null,
        synthesisMode: payload.synthesisMode || 'FALLBACK_EXTRACTION',
        modelVersion: payload.modelVersion ?? null,
        degradedReason: payload.degradedReason ?? null,
        suggestedPastHistory: suggestion,
        sources: Array.isArray(payload.sources) ? payload.sources : [],
        warnings: Array.isArray(payload.warnings) ? payload.warnings : [],
        allergyStatus: payload.allergyStatus ?? null,
        appliedMode,
        previousPastHistory,
      }
      pastHistoryTrace.value = trace
      pastHistoryError.value = ''
      return trace
    } catch (error) {
      if (alive()) {
        const message = toErrorMessage(error, 'AI 调取历史病历失败')
        if (silent) {
          pastHistoryError.value = message
        } else {
          pastHistoryError.value = message
          fail(message)
        }
      }
      return null
    } finally {
      if (asyncScopeAllows(pastHistoryScope, token, true)) {
        extractingPastHistory.value = false
      }
    }
  }

  async function loadHistoryTimeline(): Promise<void> {
    const track = category.value
    const id = scopeId()
    if (!id) {
      clearHistoryState()
      return
    }
    const token = nextAsyncToken(historyScope)
    const alive = () => asyncScopeAllows(
      historyScope,
      token,
      category.value === track && scopeId() === id,
    )
    historyLoading.value = true
    historyError.value = ''
    const key = stableWriteKey(historyWriteBag, {
      action: 'loadHistoryTimeline',
      track,
      id,
    })
    const body: EmrHistoryToolRequestBody = track === 'INPATIENT'
      ? {
          encounterId: id,
          args: {
            encounterId: id,
            synthesizePastHistory: 'false',
          },
        }
      : {
          args: {
            registrationId: id,
            synthesizePastHistory: 'false',
          },
        }
    try {
      const execution = await aiApi.executeEmrHistoryTool(body, key)
      if (!alive()) {
        return
      }
      resetWriteKey(historyWriteBag)
      const records = normalizeConsultationHistory(execution.result ?? {})
      historyRecords.value = records
      const selectedExists = records.some(
        (record) => record.recordId === selectedHistoryRecordId.value,
      )
      if (!selectedExists) {
        selectedHistoryRecordId.value = records[0]?.recordId ?? ''
      }
    } catch (error) {
      if (alive()) {
        historyError.value = toErrorMessage(error, '既往记录加载失败')
      }
    } finally {
      if (asyncScopeAllows(historyScope, token, true)) {
        historyLoading.value = false
      }
    }
  }

  function selectHistoryRecord(recordId: string): void {
    const id = String(recordId ?? '').trim()
    if (historyRecords.value.some((record) => record.recordId === id)) {
      selectedHistoryRecordId.value = id
    }
  }

  function applyPastHistoryDraft(mode: 'append' | 'replace') {
    const trace = pastHistoryTrace.value
    if (!trace) {
      return
    }
    const suggestion = trace.suggestedPastHistory.trim()
    if (!suggestion) {
      return
    }
    const previous = form.pastHistory
    if (mode === 'append') {
      form.pastHistory = previous.trim() ? `${previous.trimEnd()}\n${suggestion}` : suggestion
    } else {
      form.pastHistory = suggestion
    }
    pastHistoryTrace.value = {
      ...trace,
      previousPastHistory: previous,
      appliedMode: mode === 'append' ? 'APPEND' : 'REPLACE',
    }
  }

  function undoPastHistoryApply() {
    const trace = pastHistoryTrace.value
    if (!trace) {
      return
    }
    form.pastHistory = trace.previousPastHistory ?? ''
    pastHistoryTrace.value = {
      ...trace,
      appliedMode: 'PREVIEW',
    }
  }

  function resetDraft() {
    invalidateRequests()
    nextAsyncToken(polls)
    clearHistoryState()
    clearTimer()
    resetWriteKey(pastHistoryWriteBag)
    extractingPastHistory.value = false
    pastHistoryTrace.value = null
    pastHistoryError.value = ''
    current.value = null
    generation.value = null
    errorMessage.value = ''
    form.chiefComplaint = ''
    form.presentIllness = ''
    form.pastHistory = ''
    form.physicalExam = ''
    form.initialDiagnosis = ''
    form.note = ''
  }

  return {
    category,
    encounterId,
    registrationId,
    current,
    generation,
    encounters,
    templates,
    loading,
    saving,
    extractingPastHistory,
    pastHistoryTrace,
    pastHistoryError,
    historyRecords,
    historyLoading,
    historyError,
    selectedHistoryRecordId,
    errorMessage,
    form,
    lockedTrack,
    loadLookups,
    load,
    loadHistoryTimeline,
    selectHistoryRecord,
    saveDraft,
    saveAndGenerate,
    cancelGeneration,
    extractPastHistory,
    applyPastHistoryDraft,
    undoPastHistoryApply,
    resetDraft,
    clearPoll: clearTimer,
    readonly: () => isConsultationReadonly(current.value?.status),
  }
}

export type ConsultationStation = ReturnType<typeof useConsultations>
