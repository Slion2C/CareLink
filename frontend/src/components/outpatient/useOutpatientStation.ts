import { ElMessage, ElMessageBox } from 'element-plus'
import { createApplication, submitApplication } from '@/api/admissions'
import { resetWriteKey, stableWriteKey, emptyWriteKey } from '@/utils/stableWriteKey'
import { isDuplicateAdmissionMessage } from '@/utils/admissionFlow'
import { computed, nextTick, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useOutpatientCall } from '@/composables/useOutpatientCall'
import { useAllergy } from '@/composables/useAllergy'
import { useOutpatientExam } from '@/composables/useOutpatientExam'
import { useOutpatientPrescription } from '@/composables/useOutpatientPrescription'
import { isConsultationReadonly, useConsultations } from '@/composables/useConsultations'
import { useRolePermissions } from '@/composables/useRolePermissions'
import { useAuthStore } from '@/stores/auth'
import {
  callDisplayPhase,
  callResultMatchesVisitDate,
  formatArrivalClock,
  visibleCurrentCall,
} from '@/components/outpatient/outpatientPanelHelpers'
import { safeMessage } from '@/composables/clinicalAsync'
import type { OutpatientCallView } from '@/api/outpatientCall'

export function useOutpatientStation() {

type VisitStep = 'queue' | 'consultation' | 'exam' | 'prescription' | 'emr'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const { canAccessOutpatientStation } = useRolePermissions()

const registrationId = ref(typeof route.query.registrationId === 'string' ? route.query.registrationId : '')
const patientId = ref(typeof route.query.patientId === 'string' ? route.query.patientId : '')
const STEP_IDS: VisitStep[] = ['queue', 'consultation', 'exam', 'prescription', 'emr']
const queryStep = typeof route.query.step === 'string' ? route.query.step as VisitStep : null
const activeStep = ref<VisitStep>(
  queryStep && STEP_IDS.includes(queryStep)
    ? queryStep
    : ((registrationId.value || patientId.value) ? 'consultation' : 'queue'),
)

// 选中挂号/患者与当前步骤同步到 URL：刷新或重登后按挂号从后端恢复检查单等状态。
function syncSelectionToRoute() {
  const query: Record<string, string> = {}
  if (registrationId.value.trim()) query.registrationId = registrationId.value.trim()
  if (patientId.value.trim()) query.patientId = patientId.value.trim()
  if (activeStep.value !== 'queue') query.step = activeStep.value
  const current = route.query ?? {}
  const same = Object.keys(query).length === Object.keys(current).length
    && Object.entries(query).every(([key, value]) => current[key] === value)
  if (!same) void router.replace?.({ query })?.catch?.(() => undefined)
}
const allergyDrawerOpen = ref(false)

const callStation = useOutpatientCall()
const allergyStation = useAllergy()
const examStation = useOutpatientExam()
const prescriptionStation = useOutpatientPrescription()
const consultationStation = useConsultations()

const currentCall = computed(() => visibleCurrentCall(
  callStation.queue.value?.currentCall ?? null,
  callStation.lastCall.value,
  callStation.activeVisitDate.value,
))

const selectedQueueRow = computed(() => {
  const id = registrationId.value.trim()
  if (!id) return null
  if (currentCall.value?.registrationId === id) return currentCall.value
  const queue = callStation.queue.value
  return queue && queue.visitDate === callStation.activeVisitDate.value
    ? queue.waiting.find((row) => row.registrationId === id)
      ?? (queue.skipped ?? []).find((row) => row.registrationId === id) ?? null
    : null
})

const selectedCall = computed<OutpatientCallView | null>(() => {
  const id = registrationId.value.trim()
  if (!id) return null
  if (currentCall.value?.registrationId === id) return currentCall.value
  if (selectedQueueRow.value) return selectedQueueRow.value
  const lastCall = callStation.lastCall.value
  if (lastCall
    && lastCall.registrationId === id
    && callResultMatchesVisitDate(lastCall, callStation.activeVisitDate.value)) {
    return lastCall
  }
  return null
})

// 接诊上下文选择器：今日队列（叫号中+候诊+过号）选挂号单，患者编号自动带入，不手输
const queueContextOptions = computed(() => {
  const rows = new Map<string, OutpatientCallView>()
  if (currentCall.value) rows.set(currentCall.value.registrationId, currentCall.value)
  for (const row of callStation.queue.value?.waiting ?? []) rows.set(row.registrationId, row)
  for (const row of callStation.queue.value?.skipped ?? []) rows.set(row.registrationId, row)
  return [...rows.values()].map((row) => ({
    value: row.registrationId,
    patientId: row.patientId,
    label: `${row.patientName?.trim() || '患者'} · 排队号 #${row.queueNo ?? '—'} · 挂号单 ${row.registrationId}`,
  }))
})

function onQueueContextChange(registration: string) {
  const hit = queueContextOptions.value.find((item) => item.value === registration)
  if (hit) patientId.value = hit.patientId
}

const selectedCallPhase = computed(() => callDisplayPhase(
  selectedCall.value,
  callStation.isCallArrived(selectedCall.value),
))

const selectedPatientName = computed(() => {
  const call = selectedCall.value
  // 姓名只认与当前患者编号一致的叫号行，避免手动改编号后仍显示上一位患者姓名。
  if (!call || call.patientId !== patientId.value.trim()) return ''
  return call.patientName?.trim() ?? ''
})

const selectedHeaderStatusText = computed(() => {
  const row = selectedQueueRow.value
  if (!row) return ''
  const phase = callDisplayPhase(row, callStation.isCallArrived(row))
  const queueText = `排队号 #${row.queueNo ?? '—'}`
  if (phase.phase === 'CALLING') {
    return `${queueText} · 呼叫中（第 ${row.callCount || 1} 次，待患者进入诊室）`
  }
  if (phase.phase === 'ARRIVED') {
    const time = formatArrivalClock(callStation.arrivalTimeOf(row))
    return `${queueText} · 已到诊 · 接诊中${time ? `（${time}）` : ''}`
  }
  if (phase.phase === 'CHECKED_IN') return `${queueText} · 已签到`
  if (phase.phase === 'SKIPPED') return `${queueText} · 已过号`
  if (phase.phase === 'VISITED') return `${queueText} · 已完成`
  return `${queueText} · 候诊中`
})

const allergyRisk = computed(() => {
  const status = allergyStation.profile.value?.allergyStatus
  if (!status) {
    return { label: '过敏史待核查', tone: 'neutral' }
  }
  if (status === 'UNKNOWN') {
    return { label: '过敏史未核实', tone: 'danger' }
  }
  if (status === 'HAS_ALLERGY') {
    return { label: '有已知过敏史', tone: 'warning' }
  }
  if (status === 'NONE_KNOWN') {
    return { label: '无已知过敏', tone: 'success' }
  }
  return { label: '过敏史待核查', tone: 'neutral' }
})

const step1Done = computed(() => {
  const id = registrationId.value.trim()
  if (!id) return false
  const active = selectedCall.value
  if (active && active.registrationId === id && active.status === 'IN_PROGRESS') {
    return callStation.isCallArrived(active)
  }
  return Boolean(currentCall.value?.registrationId === id)
    || Boolean(selectedQueueRow.value)
    || (callResultMatchesVisitDate(callStation.lastCheckIn.value, callStation.activeVisitDate.value)
      && callStation.lastCheckIn.value?.registrationId === id)
    || (callResultMatchesVisitDate(callStation.lastCall.value, callStation.activeVisitDate.value)
      && callStation.lastCall.value?.registrationId === id)
})

const step2Done = computed(() =>
  Boolean(
    consultationStation.current.value
    || consultationStation.form.chiefComplaint.trim(),
  ))

const step3Done = computed(() =>
  Boolean(examStation.currentOrder.value) || examStation.ordersHistory.value.length > 0)

const step4Done = computed(() =>
  prescriptionStation.prescriptions.value.length > 0 || Boolean(prescriptionStation.lastArchive.value))

const step5Done = computed(() =>
  Boolean(
    consultationStation.current.value?.emrRecordId
    || consultationStation.current.value?.status === 'RECORD_SIGNED'
    || consultationStation.current.value?.status === 'RECORD_GENERATED'
    || consultationStation.generation.value?.status === 'SUCCEEDED',
  ))

const steps = computed<Array<{ id: VisitStep; index: string; label: string; done: boolean }>>(() => [
  { id: 'queue', index: '1', label: '候诊叫号', done: step1Done.value },
  { id: 'consultation', index: '2', label: '问病记录', done: step2Done.value },
  { id: 'exam', index: '3', label: '检查检验', done: step3Done.value },
  { id: 'prescription', index: '4', label: '门诊处方', done: step4Done.value },
  { id: 'emr', index: '5', label: '生成病历', done: step5Done.value },
])

watch([registrationId, patientId], ([nextReg, nextPid]) => {
  const cleanReg = nextReg.trim()
  const cleanPid = nextPid.trim()
  allergyStation.resetContext()
  examStation.resetContext()
  prescriptionStation.resetContext()
  consultationStation.registrationId.value = cleanReg
  consultationStation.resetDraft()
  if (!cleanReg && !cleanPid) {
    activeStep.value = 'queue'
  } else if (activeStep.value === 'queue') {
    activeStep.value = 'consultation'
  }
  syncSelectionToRoute()
  if (cleanReg) {
    // 选中患者即按挂号恢复检查单与处方列表，不必等进入对应页才拉取。
    void examStation.loadByRegistration(cleanReg).catch(() => undefined)
    void prescriptionStation.loadByRegistration(cleanReg).catch(() => undefined)
  }
  if (cleanPid) {
    void nextTick(() => {
      if (registrationId.value.trim() !== cleanReg || patientId.value.trim() !== cleanPid) {
        return
      }
      if (cleanReg) {
        void consultationStation.load({ silentNotFound: true }).catch(() => undefined)
      }
      void allergyStation.loadProfile(cleanPid, {
        purpose: 'OUTPATIENT',
        registrationId: cleanReg,
      }).catch(() => undefined)
    })
  }
}, { flush: 'sync', immediate: true })

function selectStep(step: VisitStep) {
  activeStep.value = step
  syncSelectionToRoute()
  const cleanReg = registrationId.value.trim()
  if ((step === 'exam' || step === 'emr') && cleanReg) {
    void examStation.loadByRegistration(cleanReg).catch(() => undefined)
  }
  if ((step === 'prescription' || step === 'emr') && cleanReg) {
    void prescriptionStation.loadByRegistration(cleanReg).catch(() => undefined)
  }
}

async function recallSelected() {
  const id = registrationId.value.trim()
  if (!canAccessOutpatientStation.value || !id || callStation.submitting.value) {
    return
  }
  try {
    const call = await callStation.callPatient(id)
    if (callResultMatchesVisitDate(call, callStation.activeVisitDate.value)) {
      safeMessage('success', '已重呼当前患者')
    }
  } catch {
    safeMessage('error', callStation.errorMessage.value || '重呼失败')
  }
}

async function skipSelected() {
  const id = registrationId.value.trim()
  if (!canAccessOutpatientStation.value || !id || callStation.submitting.value) {
    return
  }
  try {
    await callStation.skipPatient(id, '门诊工作站过号')
    safeMessage('success', '已标记过号')
    await callStation.loadQueue(callStation.activeVisitDate.value)
  } catch {
    safeMessage('error', callStation.errorMessage.value || '过号操作失败')
  }
}

async function restoreSelectedSkipped() {
  const id = registrationId.value.trim()
  if (!canAccessOutpatientStation.value || !id || callStation.submitting.value) {
    return
  }
  try {
    const view = await callStation.restoreSkipped(id)
    safeMessage('success', `已恢复候诊，排到队尾（新排队号 #${view.queueNo ?? '—'}），可叫号`)
    await callStation.loadQueue(callStation.activeVisitDate.value)
  } catch {
    safeMessage('error', callStation.errorMessage.value || '过号恢复失败')
  }
}

async function confirmSelectedArrival(callOverride?: OutpatientCallView | null) {
  const call = callOverride ?? selectedCall.value
  if (!canAccessOutpatientStation.value || !call) {
    return
  }
  const arrivedAt = await callStation.confirmArrival(call)
  if (!arrivedAt) {
    return
  }
  const cleanReg = call.registrationId.trim()
  const cleanPid = call.patientId.trim()
  if (registrationId.value.trim() !== cleanReg) {
    registrationId.value = cleanReg
  }
  if (patientId.value.trim() !== cleanPid) {
    patientId.value = cleanPid
  }
  activeStep.value = 'consultation'
  await nextTick()
  if (registrationId.value.trim() !== cleanReg || patientId.value.trim() !== cleanPid) {
    return
  }
  if (consultationStation.registrationId.value !== cleanReg) {
    consultationStation.registrationId.value = cleanReg
  }
  if (!consultationStation.current.value) {
    await consultationStation.load({ silentNotFound: true })
  }
  if (registrationId.value.trim() !== cleanReg || patientId.value.trim() !== cleanPid) {
    return
  }
  if (isConsultationReadonly(consultationStation.current.value?.status)) {
    return
  }
  if (consultationStation.form.pastHistory.trim() !== '') {
    return
  }
  await consultationStation.extractPastHistory({
    patientId: cleanPid || undefined,
    silent: true,
  })
}

async function completeSelectedVisit(callOverride?: OutpatientCallView | null) {
  const call = callOverride ?? selectedCall.value ?? currentCall.value
  const regId = (call?.registrationId ?? registrationId.value).trim()
  if (!canAccessOutpatientStation.value || !regId || callStation.submitting.value) {
    return
  }
  try {
    const view = await callStation.completeVisit(regId, call?.doctorId)
    if (view) {
      safeMessage('success', `已完成接诊（挂号 ${view.registrationId}），可呼叫下一位`)
      await callStation.loadQueue(callStation.activeVisitDate.value)
    }
  } catch {
    safeMessage('error', callStation.errorMessage.value || '完成接诊失败')
  }
}

const admitOpen = ref(false)
const admitSaving = ref(false)
const admitDept = ref('1001')
const admitDiagnosis = ref('')
const admitReason = ref('')
const admitKey = emptyWriteKey()
function openAdmit() {
  admitDiagnosis.value = consultationStation.form.initialDiagnosis || ''
  admitReason.value = consultationStation.form.chiefComplaint || ''
  admitOpen.value = true
}
async function submitAdmit() {
  if (!admitReason.value.trim()) { ElMessage.warning('请填写入院理由'); return }
  admitSaving.value = true
  try {
    const payload = {
      patientId: patientId.value,
      sourceType: 'OUTPATIENT' as const,
      targetDepartmentId: admitDept.value,
      applicantDepartmentId: auth.departmentId || '1001',
      admissionReason: admitReason.value.trim(),
      sourceRegistrationId: registrationId.value,
      preliminaryDiagnosisName: admitDiagnosis.value.trim() || undefined,
    }
    const idemKey = stableWriteKey(admitKey, { action: 'admit', ...payload })
    const created = await createApplication(payload, idemKey)
    await submitApplication(created.applicationId, created.version, idemKey)
    resetWriteKey(admitKey)
    ElMessage.success('入院申请已提交，等待护士长接收')
    admitOpen.value = false
  } catch (e) {
    const message = e instanceof Error ? e.message : '入院申请提交失败'
    if (isDuplicateAdmissionMessage(message)) {
      admitOpen.value = false
      await ElMessageBox.alert(message, '不能重复收住院', {
        type: 'error',
        confirmButtonText: '知道了',
      }).catch(() => undefined)
    } else {
      ElMessage.error(message)
    }
  } finally { admitSaving.value = false }
}
function openEmr() {
  if (!registrationId.value || !patientId.value) {
    ElMessage.warning('请先在候诊队列选择患者')
    return
  }
  void router.push({
    path: '/emr',
    query: {
      category: 'OUTPATIENT',
      registrationId: registrationId.value,
      patientId: patientId.value,
    },
  })
}

onUnmounted(() => {
  callStation.dispose()
  allergyStation.dispose()
  examStation.dispose()
  prescriptionStation.dispose()
  consultationStation.clearPoll()

})

  return { route, router, canAccessOutpatientStation, registrationId, patientId, STEP_IDS, queryStep, activeStep, syncSelectionToRoute, allergyDrawerOpen, callStation, allergyStation, examStation, prescriptionStation, consultationStation, currentCall, selectedQueueRow, selectedCall, queueContextOptions, onQueueContextChange, selectedCallPhase, selectedPatientName, selectedHeaderStatusText, allergyRisk, step1Done, step2Done, step3Done, step4Done, steps, selectStep, recallSelected, skipSelected, restoreSelectedSkipped, confirmSelectedArrival, completeSelectedVisit, admitOpen, admitSaving, admitDept, admitDiagnosis, admitReason, openAdmit, submitAdmit, openEmr }
}
