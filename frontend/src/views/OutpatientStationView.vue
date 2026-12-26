<script setup lang="ts">
import { ElMessage, ElMessageBox } from 'element-plus'
import { createApplication, submitApplication } from '@/api/admissions'
import { stableWriteKey, emptyWriteKey } from '@/utils/stableWriteKey'
import { isDuplicateAdmissionMessage } from '@/utils/admissionFlow'
import { computed, nextTick, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import AppShell from '@/components/AppShell.vue'
import OutpatientQueueSidebar from '@/components/outpatient/OutpatientQueueSidebar.vue'
import OutpatientConsultationSection from '@/components/outpatient/OutpatientConsultationSection.vue'
import OutpatientCopilotAside from '@/components/outpatient/OutpatientCopilotAside.vue'
import OutpatientAllergyPanel from '@/components/outpatient/OutpatientAllergyPanel.vue'
import OutpatientExamPanel from '@/components/outpatient/OutpatientExamPanel.vue'
import OutpatientPrescriptionPanel from '@/components/outpatient/OutpatientPrescriptionPanel.vue'
import { useOutpatientCall } from '@/composables/useOutpatientCall'
import { useAllergy } from '@/composables/useAllergy'
import { useOutpatientExam } from '@/composables/useOutpatientExam'
import { useOutpatientPrescription } from '@/composables/useOutpatientPrescription'
import { isConsultationReadonly, useConsultations } from '@/composables/useConsultations'
import { useRolePermissions } from '@/composables/useRolePermissions'
import {
  callDisplayPhase,
  callResultMatchesVisitDate,
  formatArrivalClock,
  visibleCurrentCall,
} from '@/components/outpatient/outpatientPanelHelpers'
import { safeMessage } from '@/composables/clinicalAsync'
import { displayName } from '@/utils/labels'
import type { OutpatientCallView } from '@/api/outpatientCall'

type VisitStep = 'queue' | 'consultation' | 'exam' | 'prescription'

const route = useRoute()
const router = useRouter()
const { canAccessOutpatientStation } = useRolePermissions()

const registrationId = ref(typeof route.query.registrationId === 'string' ? route.query.registrationId : '')
const patientId = ref(typeof route.query.patientId === 'string' ? route.query.patientId : '')
const STEP_IDS: VisitStep[] = ['queue', 'consultation', 'exam', 'prescription']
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
    consultationStation.current.value?.emrRecordId
    || consultationStation.current.value?.status === 'RECORD_SIGNED'
    || consultationStation.current.value?.status === 'RECORD_GENERATED'
    || consultationStation.generation.value?.status === 'SUCCEEDED'
    || consultationStation.form.chiefComplaint.trim(),
  ))

const step3Done = computed(() =>
  Boolean(examStation.currentOrder.value) || examStation.ordersHistory.value.length > 0)

const step4Done = computed(() =>
  prescriptionStation.prescriptions.value.length > 0 || Boolean(prescriptionStation.lastArchive.value))

const steps = computed<Array<{ id: VisitStep; index: string; label: string; done: boolean }>>(() => [
  { id: 'queue', index: '1', label: '候诊叫号', done: step1Done.value },
  { id: 'consultation', index: '2', label: '问病与病历', done: step2Done.value },
  { id: 'exam', index: '3', label: '检查检验', done: step3Done.value },
  { id: 'prescription', index: '4', label: '处方归档', done: step4Done.value },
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
    // 选中患者即按挂号恢复检查单列表，不必等进入检查页才拉取。
    void examStation.loadByRegistration(cleanReg).catch(() => undefined)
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
  if (step === 'exam' && registrationId.value.trim()) {
    void examStation.loadByRegistration(registrationId.value.trim()).catch(() => undefined)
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
function openAdmit() {
  admitDiagnosis.value = consultationStation.form.initialDiagnosis || ''
  admitReason.value = consultationStation.form.chiefComplaint || ''
  admitOpen.value = true
}
async function submitAdmit() {
  if (!admitReason.value.trim()) { ElMessage.warning('请填写入院理由'); return }
  admitSaving.value = true
  try {
    const created = await createApplication({
      patientId: patientId.value,
      sourceType: 'OUTPATIENT',
      targetDepartmentId: admitDept.value,
      applicantDepartmentId: admitDept.value,
      admissionReason: admitReason.value.trim(),
      sourceRegistrationId: registrationId.value,
      preliminaryDiagnosisName: admitDiagnosis.value.trim() || undefined,
    }, stableWriteKey(emptyWriteKey(), 'admit-create'))
    await submitApplication(created.applicationId, created.version, stableWriteKey(emptyWriteKey(), 'admit-submit'))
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
</script>

<template>
  <AppShell title="门诊医生站">
    <div class="outpatient-workbench">
      <OutpatientQueueSidebar
        :station="callStation"
        :registration-id="registrationId"
        :patient-id="patientId"
        @update:registration-id="(value) => (registrationId = value)"
        @update:patient-id="(value) => (patientId = value)"
        @confirm-arrival="confirmSelectedArrival"
        @complete-visit="completeSelectedVisit"
      />

      <main class="encounter-panel">
        <header class="patient-header">
          <div class="patient-heading">
            <div class="patient-avatar" aria-hidden="true">
              {{ selectedPatientName ? selectedPatientName.slice(0, 1) : '患' }}
            </div>
            <div class="patient-info">
              <div class="patient-title-line">
                <h1>{{ patientId ? displayName(selectedPatientName) : '未选择患者' }}</h1>
                <span class="status-tag" :class="selectedCallPhase.phase === 'CALLING' || selectedCallPhase.phase === 'ARRIVED' ? 'treating' : 'wait'">
                  挂号 {{ registrationId || '未设置' }} · 患者编号 {{ patientId || '未设置' }}
                </span>
                <span class="allergy-pill" :class="allergyRisk.tone">{{ allergyRisk.label }}</span>
              </div>
              <p v-if="selectedHeaderStatusText">{{ selectedHeaderStatusText }}</p>
              <p v-else>从左侧候诊队列选择患者开始接诊。</p>
            </div>
          </div>

          <div class="patient-actions">
            <template v-if="selectedCallPhase.phase === 'CALLING'">
              <el-button
                size="small"
                type="primary"
                :disabled="!canAccessOutpatientStation || !selectedCall || callStation.submitting.value"
                @click="confirmSelectedArrival(selectedCall)"
              >
                确认患者到达
              </el-button>
              <el-button
                size="small"
                :loading="callStation.submitting.value"
                :disabled="!canAccessOutpatientStation || !registrationId || callStation.submitting.value"
                @click="recallSelected"
              >
                重呼
              </el-button>
              <el-button
                size="small"
                type="warning"
                :disabled="!canAccessOutpatientStation || !registrationId || callStation.submitting.value"
                @click="skipSelected"
              >
                过号
              </el-button>
            </template>
            <template v-else-if="selectedCallPhase.phase === 'ARRIVED'">
              <el-button
                size="small"
                type="success"
                :loading="callStation.submitting.value"
                :disabled="!canAccessOutpatientStation || !registrationId || callStation.submitting.value"
                @click="completeSelectedVisit(selectedCall)"
              >
                完成接诊
              </el-button>
            </template>
            <template v-else-if="selectedCallPhase.phase === 'SKIPPED'">
              <el-button
                size="small"
                type="primary"
                :loading="callStation.submitting.value"
                :disabled="!canAccessOutpatientStation || !registrationId || callStation.submitting.value"
                @click="restoreSelectedSkipped"
              >
                恢复候诊（排队尾）
              </el-button>
            </template>
            <template v-else>
              <el-button
                size="small"
                type="primary"
                :loading="callStation.submitting.value"
                :disabled="!canAccessOutpatientStation || !registrationId || callStation.submitting.value"
                @click="recallSelected"
              >
                重呼
              </el-button>
              <el-button
                size="small"
                type="warning"
                :disabled="!canAccessOutpatientStation || !registrationId || callStation.submitting.value"
                @click="skipSelected"
              >
                过号
              </el-button>
            </template>
            <el-button size="small" @click="openEmr">打开电子病历</el-button>
            <el-button size="small" type="success" :disabled="!registrationId || !patientId" @click="openAdmit">收住院</el-button>
          </div>

          <div class="context-manual">
            <span class="context-manual-label">接诊患者</span>
            <el-select
              v-model="registrationId"
              size="small"
              filterable
              allow-create
              default-first-option
              placeholder="从今日候诊队列选择患者"
              style="width: 320px"
              @change="onQueueContextChange"
            >
              <el-option
                v-for="item in queueContextOptions"
                :key="item.value"
                :label="item.label"
                :value="item.value"
              />
            </el-select>
            <span v-if="patientId" class="context-manual-label">患者编号 {{ patientId }}</span>
          </div>
        </header>
        <el-dialog v-model="admitOpen" title="收住院 · 入院申请" width="560px" align-center>
          <el-form label-width="110px">
            <el-form-item label="患者编号"><el-input v-model="patientId" disabled style="width:180px" /></el-form-item>
            <el-form-item label="门诊挂号单"><el-input v-model="registrationId" disabled style="width:220px" /></el-form-item>
            <el-form-item label="拟收治科室">
              <el-select v-model="admitDept" style="width:200px">
                <el-option label="心内科" value="1001" /><el-option label="呼吸科" value="1002" />
              </el-select>
            </el-form-item>
            <el-form-item label="初步诊断"><el-input v-model="admitDiagnosis" style="width:300px" placeholder="如 社区获得性肺炎" /></el-form-item>
            <el-form-item label="入院理由"><el-input v-model="admitReason" type="textarea" :rows="3" placeholder="病情及收住院原因" /></el-form-item>
          </el-form>
          <template #footer>
            <el-button @click="admitOpen = false">取消</el-button>
            <el-button type="primary" :loading="admitSaving" @click="submitAdmit">提交入院申请</el-button>
          </template>
        </el-dialog>

        <nav class="visit-stepper" aria-label="接诊进度">
          <template v-for="(step, index) in steps" :key="step.id">
            <button
              type="button"
              class="step"
              :class="{ active: activeStep === step.id, done: step.done }"
              :aria-current="activeStep === step.id ? 'step' : undefined"
              @click="selectStep(step.id)"
            >
              <b>{{ step.index }}</b>
              <span>{{ step.label }}</span>
            </button>
            <span v-if="index < steps.length - 1" class="step-connector" aria-hidden="true"></span>
          </template>
        </nav>

        <div v-if="selectedCallPhase.phase === 'CALLING'" class="arrival-banner" role="status">
          <div class="arrival-banner-text">
            <strong>呼叫中 · 等待患者进入诊室</strong>
            <span>
              挂号 {{ selectedCall?.registrationId }} · 排队号 #{{ selectedCall?.queueNo ?? '—' }}，
              请确认患者到达后开始接诊。
            </span>
          </div>
          <div class="arrival-banner-actions">
            <el-button
              type="primary"
              size="small"
              :disabled="!canAccessOutpatientStation || !selectedCall"
              @click="confirmSelectedArrival(selectedCall)"
            >
              确认患者到达
            </el-button>
            <el-button
              size="small"
              :loading="callStation.submitting.value"
              :disabled="!canAccessOutpatientStation || !selectedCall || callStation.submitting.value"
              @click="recallSelected"
            >
              重呼
            </el-button>
            <el-button
              type="warning"
              size="small"
              :disabled="!canAccessOutpatientStation || !selectedCall || callStation.submitting.value"
              @click="skipSelected"
            >
              过号
            </el-button>
          </div>
        </div>

        <div class="stage-content">
          <template v-if="activeStep === 'queue'">
            <section class="queue-stage section-card">
              <div class="section-title">候诊叫号</div>
              <div class="section-body queue-stage-body">
                <p>当前叫号：{{ currentCall ? `${displayName(currentCall.patientName)}（挂号 ${currentCall.registrationId} · 患者编号 ${currentCall.patientId}）` : '暂无' }}</p>
                <p>请从左侧候诊队列选择患者、代签到或点击叫下一位，随后进入问病与病历。</p>
                <div class="queue-stage-actions">
                  <el-button type="primary" size="small" @click="selectStep('consultation')">进入问病与病历</el-button>
                  <el-button size="small" @click="selectStep('exam')">查看检查检验</el-button>
                  <el-button size="small" @click="selectStep('prescription')">查看处方归档</el-button>
                </div>
              </div>
            </section>
          </template>

          <OutpatientConsultationSection
            v-if="activeStep === 'consultation'"
            :station="consultationStation"
            :registration-id="registrationId"
            :patient-id="patientId"
          />

          <div v-else-if="activeStep === 'exam'" class="stage-panel">
            <OutpatientExamPanel
              :station="examStation"
              :registration-id="registrationId"
              :patient-id="patientId"
            />
          </div>

          <div v-else-if="activeStep === 'prescription'" class="stage-panel">
            <OutpatientPrescriptionPanel
              :station="prescriptionStation"
              :registration-id="registrationId"
              :patient-id="patientId"
            />
          </div>
        </div>
      </main>

      <OutpatientCopilotAside
        :allergy-station="allergyStation"
        :exam-station="examStation"
        :prescription-station="prescriptionStation"
        :consultation-station="consultationStation"
        :registration-id="registrationId"
        :patient-id="patientId"
        @open-allergy="allergyDrawerOpen = true"
      />
    </div>

    <el-drawer
      v-model="allergyDrawerOpen"
      title="过敏史核查与审计"
      size="760px"
      append-to-body
    >
      <OutpatientAllergyPanel
        :station="allergyStation"
        :registration-id="registrationId"
        :patient-id="patientId"
        :managed-context="true"
        @update:patient-id="(value) => (patientId = value)"
      />
    </el-drawer>
  </AppShell>
</template>

<style scoped>
.outpatient-workbench {
  display: grid;
  grid-template-columns: 256px minmax(480px, 1fr) 336px;
  min-height: calc(100vh - 112px);
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  overflow: hidden;
  background: var(--surface);
}

.encounter-panel {
  min-width: 0;
  overflow-y: auto;
  background: var(--surface);
}

.patient-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
  padding: 16px 20px 14px;
  border-bottom: 1px solid var(--border);
}

.patient-heading {
  display: flex;
  gap: 12px;
  min-width: 0;
  flex: 1;
}

.patient-avatar {
  width: 44px;
  height: 44px;
  flex: 0 0 auto;
  display: grid;
  place-items: center;
  border-radius: 50%;
  background: var(--accent-soft);
  color: var(--accent);
  font: 600 16px/1 var(--font-display);
}

.patient-info {
  min-width: 0;
}

.patient-title-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 7px;
}

.patient-title-line h1 {
  margin: 0;
  font: 700 19px/1.2 var(--font-display);
}

.patient-info p {
  margin: 5px 0 0;
  color: var(--muted);
  font-size: 11px;
}

.allergy-pill {
  display: inline-flex;
  align-items: center;
  padding: 3px 8px;
  border-radius: 999px;
  font-size: 10px;
  font-weight: 500;
}

.allergy-pill.danger {
  background: var(--danger-soft);
  color: var(--danger);
}

.allergy-pill.warning {
  background: var(--warning-soft);
  color: var(--warning);
}

.allergy-pill.success {
  background: var(--success-soft);
  color: var(--success);
}

.allergy-pill.neutral {
  background: var(--fg-soft);
  color: var(--muted);
}

.patient-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  flex-shrink: 0;
}

.context-manual {
  width: 100%;
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding-top: 10px;
  border-top: 1px dashed var(--border);
}

.context-manual-label {
  color: var(--muted);
  font-size: 11px;
}

.visit-stepper {
  display: flex;
  align-items: center;
  gap: 7px;
  padding: 10px 20px;
  border-bottom: 1px solid var(--border);
  overflow-x: auto;
}

.step {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 4px 7px;
  border: 0;
  border-radius: 999px;
  background: transparent;
  color: var(--muted);
  font-size: 11px;
  white-space: nowrap;
  cursor: pointer;
}

.step:hover {
  background: var(--fg-soft);
  color: var(--fg);
}

.step b {
  width: 18px;
  height: 18px;
  display: grid;
  place-items: center;
  border-radius: 50%;
  background: var(--fg-soft);
  font: 600 10px/1 var(--font-mono);
}

.step.done {
  color: var(--success);
}

.step.done b {
  background: var(--success-soft);
  color: var(--success);
}

.step.active {
  color: var(--accent);
  font-weight: 600;
  background: var(--accent-soft);
}

.step.active b {
  background: var(--accent);
  color: #fff;
}

.step-connector {
  flex: 0 1 26px;
  height: 1px;
  background: var(--border);
}

.arrival-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  margin: 12px 20px 0;
  padding: 10px 12px;
  border: 1px solid color-mix(in oklch, var(--warning) 35%, var(--border));
  border-radius: var(--radius-md);
  background: var(--warning-soft);
}

.arrival-banner-text {
  display: grid;
  gap: 3px;
  min-width: 0;
}

.arrival-banner-text strong {
  color: var(--warning);
  font-size: 12px;
}

.arrival-banner-text span {
  color: var(--fg);
  font-size: 11px;
  opacity: 0.86;
}

.arrival-banner-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.stage-content {
  min-width: 0;
}

.stage-panel {
  padding: 16px 20px 20px;
  border-bottom: 1px solid var(--border);
}

.queue-stage {
  margin: 16px 20px 20px;
}

.queue-stage-body p {
  margin: 0 0 8px;
  color: var(--muted);
  font-size: 12px;
}

.queue-stage-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 12px;
}

@media (max-width: 1280px) {
  .outpatient-workbench {
    grid-template-columns: 256px minmax(0, 1fr);
  }

  .outpatient-workbench > :last-child {
    grid-column: 1 / -1;
  }
}

@media (max-width: 860px) {
  .outpatient-workbench {
    grid-template-columns: 1fr;
  }

  .outpatient-workbench > :last-child {
    grid-column: auto;
  }

  .patient-header {
    padding: 12px 14px;
  }

  .visit-stepper {
    padding: 10px 14px;
  }

  .stage-panel {
    padding: 14px;
  }
}
</style>
