<script setup lang="ts">
import { computed } from 'vue'
import { examAdviceStatusLabel, labelOf } from '@/utils/labels'
import { useRouter } from 'vue-router'
import type { AllergyStation } from '@/composables/useAllergy'
import type { OutpatientExamStation } from '@/composables/useOutpatientExam'
import type { OutpatientPrescriptionStation } from '@/composables/useOutpatientPrescription'
import {
  isConsultationReadonly,
  validateConsultationForAi,
  type ConsultationStation,
} from '@/composables/useConsultations'
import { useRolePermissions } from '@/composables/useRolePermissions'
import { safeMessage } from '@/composables/clinicalAsync'

const props = defineProps<{
  allergyStation: AllergyStation
  examStation: OutpatientExamStation
  prescriptionStation: OutpatientPrescriptionStation
  consultationStation: ConsultationStation
  registrationId: string
  patientId: string
}>()

const emit = defineEmits<{
  (e: 'open-allergy'): void
}>()

const router = useRouter()
const { canViewAllergy } = useRolePermissions()

const allergyStatus = computed(() => props.allergyStation.profile.value?.allergyStatus ?? null)
const confirmedAllergens = computed(() =>
  props.allergyStation.confirmedItems.value.map((item) => item.allergenName).filter(Boolean))
const pendingCount = computed(() => props.allergyStation.pendingItems.value.length)

const consultReadonly = computed(() =>
  isConsultationReadonly(props.consultationStation.current.value?.status))
const missing = computed(() => validateConsultationForAi(props.consultationStation.form))
const consultStatusText = computed(() => {
  if (consultReadonly.value) return '已签名锁定'
  if (props.consultationStation.saving.value) return '保存中…'
  if (props.consultationStation.generation.value) {
    return `AI 生成中 · ${labelOf(props.consultationStation.generation.value.status)}`
  }
  if (props.consultationStation.current.value) {
    return `已保存 · ${labelOf(props.consultationStation.current.value.status)}`
  }
  return '尚未加载问诊'
})

const currentOrder = computed(() =>
  props.examStation.currentOrder.value ?? props.examStation.ordersHistory.value[0] ?? null)
const latestArchive = computed(() => props.prescriptionStation.lastArchive.value)
const interactionUnchecked = computed(() => props.prescriptionStation.lastInteractionUnchecked.value)
const interactionWarningCount = computed(() =>
  props.prescriptionStation.lastInteractionWarnings.value.length)

async function refreshAllergy() {
  const pid = props.patientId.trim()
  if (!pid) {
    safeMessage('warning', '请先选择患者或填写患者ID')
    return
  }
  if (!canViewAllergy.value) {
    return
  }
  try {
    await props.allergyStation.loadProfile(pid, {
      purpose: 'OUTPATIENT',
      registrationId: props.registrationId,
    })
  } catch {
    // 错误提示保留在 allergyStation.errorMessage
  }
}

function openAllergyAudit() {
  emit('open-allergy')
}

function openEmr() {
  const current = props.consultationStation.current.value
  void router.push({
    path: '/emr',
    query: {
      category: 'OUTPATIENT',
      registrationId: props.registrationId,
      patientId: props.patientId,
      ...(current?.emrRecordId ? { recordId: current.emrRecordId } : {}),
    },
  })
}
</script>

<template>
  <aside class="assistant-panel" aria-label="临床安全与诊疗摘要">
    <header class="assistant-header">
      <div class="assistant-mark" aria-hidden="true">✦</div>
      <div>
        <h2>临床安全与诊疗摘要</h2>
        <p>AI / 风控辅助 · 医生主导</p>
      </div>
      <span class="ai-badge">辅助</span>
    </header>

    <section class="assistant-section risk-section" aria-label="过敏史风控">
      <div class="assistant-section-title">
        <span>过敏史风控</span>
        <span
          class="status-chip"
          :class="allergyStatus === 'UNKNOWN' ? 'danger' : allergyStatus === 'HAS_ALLERGY' ? 'warning' : allergyStatus === 'NONE_KNOWN' ? 'success' : 'neutral'"
        >
          {{ allergyStatus === 'UNKNOWN' ? '未核实' : allergyStatus === 'HAS_ALLERGY' ? '有过敏' : allergyStatus === 'NONE_KNOWN' ? '已核实' : '未加载' }}
        </span>
      </div>

      <div v-if="allergyStation.isAllergyUnknown.value" class="alert alert-danger" role="alert">
        <strong>过敏史未核实，禁开正式处方</strong>
      </div>
      <div v-else-if="allergyStatus === 'HAS_ALLERGY'" class="alert alert-warning" role="status">
        <div>
          <strong>存在已知过敏史，请核对禁用药物</strong>
          <p>已确认过敏原：{{ confirmedAllergens.length ? confirmedAllergens.join('、') : '—' }}</p>
        </div>
      </div>
      <div v-else-if="allergyStatus === 'NONE_KNOWN'" class="alert alert-success" role="status">
        无已知过敏（已核实）
      </div>
      <div v-else class="empty-line">
        尚未加载当前患者过敏档案，建议先刷新核实。
      </div>

      <div v-if="allergyStatus" class="allergy-summary">
        <span>已确认 <b class="calm-mono">{{ allergyStation.confirmedItems.value.length }}</b> 项</span>
        <span>待核 <b class="calm-mono">{{ pendingCount }}</b> 项</span>
      </div>

      <div class="assistant-actions">
        <el-button
          size="small"
          :loading="allergyStation.loading.value"
          :disabled="!canViewAllergy"
          @click="refreshAllergy"
        >
          刷新过敏档案
        </el-button>
        <el-button size="small" type="primary" plain @click="openAllergyAudit">
          过敏史核查与审计
        </el-button>
      </div>
      <p v-if="allergyStation.errorMessage.value" class="aside-error">
        {{ allergyStation.errorMessage.value }}
      </p>
    </section>

    <section class="assistant-section" aria-label="问诊与 AI 病历摘要">
      <div class="assistant-section-title">
        <span>问诊与 AI 病历摘要</span>
        <span class="section-state">{{ consultReadonly ? '已锁定' : consultationStation.generation.value ? '生成中' : '编辑中' }}</span>
      </div>
      <div class="summary-grid">
        <div><span>问诊状态</span><strong>{{ consultStatusText }}</strong></div>
        <div><span>主诉</span><strong>{{ consultationStation.form.chiefComplaint.trim() || '—' }}</strong></div>
        <div><span>初步诊断</span><strong>{{ consultationStation.form.initialDiagnosis.trim() || '—' }}</strong></div>
      </div>
      <div v-if="missing.length" class="alert alert-warning summary-alert">
        AI 必填缺项：{{ missing.join('、') }}
      </div>
      <div v-if="consultationStation.generation.value" class="generation-meta">
        病历生成{{ labelOf(consultationStation.generation.value.status) }}
        {{ consultationStation.generation.value.progressPercent ?? '' }}%
      </div>
      <div v-if="consultationStation.errorMessage.value" class="aside-error">
        {{ consultationStation.errorMessage.value }}
      </div>
      <div class="assistant-actions">
        <el-button size="small" type="primary" plain @click="openEmr">
          {{ consultationStation.current.value?.emrRecordId ? '打开门诊病历' : '前往电子病历' }}
        </el-button>
      </div>
    </section>

    <section class="assistant-section" aria-label="检查检验洞察">
      <div class="assistant-section-title">
        <span>检查检验洞察</span>
        <span v-if="currentOrder" class="section-state">{{ currentOrder.payStatus ? labelOf(currentOrder.payStatus) : '未提交缴费' }}</span>
      </div>
      <template v-if="currentOrder">
        <div class="summary-grid">
          <div><span>检查单号</span><strong class="calm-mono">{{ currentOrder.examOrderNo }}</strong></div>
          <div><span>金额</span><strong class="calm-mono">{{ currentOrder.totalAmount }}</strong></div>
          <div><span>支付状态</span><strong>{{ labelOf(currentOrder.payStatus) }}</strong></div>
          <div><span>全部完成</span><strong>{{ currentOrder.allDone ? '是' : '否' }}</strong></div>
          <div><span>AI 建议状态</span><strong>{{ examAdviceStatusLabel(currentOrder.adviceStatus) }}</strong></div>
        </div>
        <div v-if="currentOrder.diagnosisAdvice" class="exam-advice-preview">
          <div class="exam-advice-preview__title">AI 诊断建议</div>
          <div>{{ currentOrder.diagnosisAdvice }}</div>
        </div>
      </template>
      <p v-else class="empty-line">暂未创建或加载检查检验申请。</p>
    </section>

    <section class="assistant-section" aria-label="处方与归档洞察">
      <div class="assistant-section-title">
        <span>处方与归档洞察</span>
        <span class="section-state">共 {{ prescriptionStation.prescriptions.value.length }} 张</span>
      </div>
      <div class="summary-grid">
        <div>
          <span>本挂号处方数</span>
          <strong class="calm-mono">{{ prescriptionStation.prescriptions.value.length }}</strong>
        </div>
        <div>
          <span>相互作用未核查</span>
          <strong class="calm-mono">
            {{ interactionWarningCount }} 条{{ interactionUnchecked ? ' · 待人工复核' : '' }}
          </strong>
        </div>
        <div>
          <span>最新归档号</span>
          <strong class="calm-mono">{{ latestArchive?.archiveNo ?? '—' }}</strong>
        </div>
        <div>
          <span>归档文件</span>
          <strong>{{ latestArchive?.fileId ? '已生成' : '未生成' }}</strong>
        </div>
      </div>

      <div
        v-if="interactionUnchecked || interactionWarningCount > 0"
        class="alert alert-warning summary-alert"
        role="status"
      >
        <div>
          <strong v-if="interactionUnchecked">相互作用知识库未完全覆盖，须药师人工复核</strong>
          <strong v-else>存在相互作用提示，须核对后开方</strong>
          <p v-if="interactionWarningCount > 0">已返回 {{ interactionWarningCount }} 条相互作用警示。</p>
        </div>
      </div>

      <div v-if="prescriptionStation.errorMessage.value" class="aside-error">
        {{ prescriptionStation.errorMessage.value }}
      </div>
    </section>

    <footer class="assistant-footer">
      <span class="assistant-footer-dot"></span>
      <span>仅供临床辅助，所有处置由医生确认</span>
    </footer>
  </aside>
</template>

<style scoped>
.assistant-panel {
  display: flex;
  flex-direction: column;
  min-width: 0;
  overflow-y: auto;
  background: color-mix(in oklch, var(--bg) 76%, var(--surface));
  border-left: 1px solid var(--border);
}

.assistant-header {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 16px 16px 14px;
  border-bottom: 1px solid var(--border);
}

.assistant-mark {
  width: 30px;
  height: 30px;
  flex: 0 0 auto;
  display: grid;
  place-items: center;
  border-radius: 9px;
  background: var(--accent);
  color: #fff;
  font-size: 15px;
}

.assistant-header h2 {
  margin: 0;
  font: 600 15px/1.2 var(--font-display);
}

.assistant-header p {
  margin: 3px 0 0;
  color: var(--muted);
  font-size: 11px;
}

.ai-badge {
  margin-left: auto;
  padding: 3px 7px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 10px;
}

.assistant-section {
  padding: 14px 16px;
  border-bottom: 1px solid var(--border);
}

.assistant-section-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 10px;
  font-size: 12px;
  font-weight: 700;
  color: var(--fg);
}

.status-chip,
.section-state {
  display: inline-flex;
  align-items: center;
  width: fit-content;
  padding: 3px 7px;
  border-radius: 999px;
  font-size: 10px;
  font-weight: 500;
  white-space: nowrap;
}

.status-chip.danger {
  background: var(--danger-soft);
  color: var(--danger);
}

.status-chip.warning {
  background: var(--warning-soft);
  color: var(--warning);
}

.status-chip.success {
  background: var(--success-soft);
  color: var(--success);
}

.status-chip.neutral,
.section-state {
  background: var(--fg-soft);
  color: var(--muted);
}

.assistant-section .alert {
  margin-bottom: 8px;
}

.assistant-section .alert strong {
  display: block;
  font-size: 12px;
}

.assistant-section .alert p {
  margin: 3px 0 0;
  font-size: 11px;
}

.allergy-summary {
  display: flex;
  gap: 12px;
  margin: 8px 0;
  color: var(--muted);
  font-size: 11px;
}

.allergy-summary b {
  color: var(--fg);
}

.assistant-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 8px;
}

.summary-grid {
  display: grid;
  gap: 6px;
}

.summary-grid div {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 10px;
  padding: 5px 0;
  border-bottom: 1px dashed var(--border);
  font-size: 11px;
}

.summary-grid div:last-child {
  border-bottom: 0;
}

.summary-grid span {
  color: var(--muted);
  flex-shrink: 0;
}

.summary-grid strong {
  color: var(--fg);
  font-weight: 600;
  text-align: right;
  word-break: break-word;
}

.summary-alert {
  margin-top: 8px;
}

.exam-advice-preview {
  margin-top: 8px;
  padding: 8px 10px;
  border-radius: 6px;
  border: 1px solid var(--accent-soft);
  background: var(--fg-soft);
  font-size: 12px;
  line-height: 1.5;
  color: var(--fg);
  white-space: pre-wrap;
}

.exam-advice-preview__title {
  font-weight: 600;
  color: var(--accent);
  margin-bottom: 4px;
}

.generation-meta {
  margin-top: 8px;
  color: var(--accent);
  font-size: 11px;
}

.aside-error {
  margin: 8px 0 0;
  color: var(--danger);
  font-size: 11px;
  line-height: 1.45;
}

.empty-line {
  margin: 0;
  color: var(--muted);
  font-size: 11px;
  line-height: 1.5;
}

.assistant-footer {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 12px 16px 16px;
  color: var(--muted);
  font-size: 10px;
}

.assistant-footer-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--accent);
}

@media (max-width: 1280px) {
  .assistant-panel {
    border-left: 0;
    border-top: 1px solid var(--border);
  }
}
</style>
