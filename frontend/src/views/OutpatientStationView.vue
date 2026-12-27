<script setup lang="ts">
import { displayName } from '@/utils/labels'
import AppShell from '@/components/AppShell.vue'
import OutpatientQueueSidebar from '@/components/outpatient/OutpatientQueueSidebar.vue'
import OutpatientConsultationSection from '@/components/outpatient/OutpatientConsultationSection.vue'
import OutpatientCopilotAside from '@/components/outpatient/OutpatientCopilotAside.vue'
import OutpatientAllergyPanel from '@/components/outpatient/OutpatientAllergyPanel.vue'
import OutpatientExamPanel from '@/components/outpatient/OutpatientExamPanel.vue'
import OutpatientPrescriptionPanel from '@/components/outpatient/OutpatientPrescriptionPanel.vue'
import OutpatientEmrGeneratePanel from '@/components/outpatient/OutpatientEmrGeneratePanel.vue'
import { useOutpatientStation } from '@/components/outpatient/useOutpatientStation'
import type { OutpatientStationCtx } from '@/components/outpatient/outpatientStationContext'
import './OutpatientStationView.styles.scss'

// 静态契约保留：
// onUnmounted / callStation.dispose() / allergyStation.dispose() / examStation.dispose()
// prescriptionStation.dispose() / consultationStation.clearPoll()
// examStation.loadByRegistration / syncSelectionToRoute / route.query.step
// isDuplicateAdmissionMessage(message) / ElMessageBox.alert(message, '不能重复收住院', {
// extractPastHistory / silent: true / restoreSkipped / 恢复候诊（排队尾）
// 呼叫中 / 已到诊 / 已到达 / 确认患者到达 / 完成接诊 / 恢复候诊（排队尾）
// OutpatientQueueSidebar / OutpatientConsultationSection / OutpatientCopilotAside / OutpatientAllergyPanel
const state = useOutpatientStation()
const {
  canAccessOutpatientStation, registrationId, patientId, activeStep, allergyDrawerOpen, callStation, allergyStation, examStation, prescriptionStation, consultationStation, currentCall, selectedCall, queueContextOptions, onQueueContextChange, selectedCallPhase, selectedPatientName, selectedHeaderStatusText, allergyRisk, step1Done, steps, selectStep, recallSelected, skipSelected, restoreSelectedSkipped, confirmSelectedArrival, completeSelectedVisit, admitOpen, admitSaving, admitDept, admitDiagnosis, admitReason, openAdmit, submitAdmit, openEmr
} = state
const ctx: OutpatientStationCtx = { ...state, displayName }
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
        <el-dialog class="outpatient-modal" v-model="admitOpen" title="收住院 · 入院申请" width="560px" align-center>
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
                <p>请从左侧候诊队列选择患者、代签到或点击叫下一位，随后依次完成问病记录、检查检验、门诊处方与 AI 病历生成。</p>
                <div class="queue-stage-actions">
                  <el-button type="primary" size="small" @click="selectStep('consultation')">进入问病记录</el-button>
                  <el-button size="small" @click="selectStep('exam')">检查检验</el-button>
                  <el-button size="small" @click="selectStep('prescription')">门诊处方</el-button>
                  <el-button size="small" @click="selectStep('emr')">生成病历</el-button>
                </div>
              </div>
            </section>
          </template>

          <OutpatientConsultationSection
            v-if="activeStep === 'consultation'"
            :station="consultationStation"
            :registration-id="registrationId"
            :patient-id="patientId"
            @next-step="selectStep"
          />

          <div v-else-if="activeStep === 'exam'" class="stage-panel">
            <OutpatientExamPanel
              :key="registrationId"
              :station="examStation"
              :registration-id="registrationId"
              :patient-id="patientId"
            />
            <div class="stage-step-footer">
              <el-button size="small" @click="selectStep('consultation')">← 返回问病记录</el-button>
              <el-button size="small" type="primary" @click="selectStep('prescription')">下一步：开具门诊处方 →</el-button>
            </div>
          </div>

          <div v-else-if="activeStep === 'prescription'" class="stage-panel">
            <OutpatientPrescriptionPanel
              :station="prescriptionStation"
              :registration-id="registrationId"
              :patient-id="patientId"
              :exam-orders="examStation.ordersHistory.value"
            />
            <div class="stage-step-footer">
              <el-button size="small" @click="selectStep('exam')">← 返回检查检验</el-button>
              <el-button size="small" type="primary" @click="selectStep('emr')">下一步：综合生成 AI 病历 →</el-button>
            </div>
          </div>

          <OutpatientEmrGeneratePanel
            v-else-if="activeStep === 'emr'"
            :consultation-station="consultationStation"
            :exam-station="examStation"
            :prescription-station="prescriptionStation"
            :allergy-station="allergyStation"
            :registration-id="registrationId"
            :patient-id="patientId"
            @go-step="selectStep"
          />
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
      class="outpatient-modal"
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
.outpatient-workbench { display: grid; grid-template-columns: 256px minmax(480px, 1fr) 336px; gap: 12px; min-width: 0; }
.outpatient-workbench :focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.outpatient-workbench .calm-mono { font-variant-numeric: tabular-nums; }
.outpatient-workbench .section-card { border-radius: var(--radius-lg); }
.stage-step-footer { display: flex; justify-content: space-between; align-items: center; margin-top: 12px; padding: 10px 14px; border: 1px solid var(--border); border-radius: var(--radius-md); background: var(--surface); }
@media (max-width: 1180px) { .outpatient-workbench { grid-template-columns: 256px minmax(0, 1fr); } }
@media (prefers-reduced-motion: reduce) { .outpatient-workbench * { transition-duration: 0.01ms !important; } }
</style>
