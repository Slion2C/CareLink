<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { labelOf, todayInShanghai } from '@/utils/labels'
import EmrFullRecordDrawer from '@/components/emr/EmrFullRecordDrawer.vue'
import {
  isConsultationReadonly,
  templatesForConsultationTrack,
  validateConsultationForAi,
  type ConsultationStation,
} from '@/composables/useConsultations'
import type { OutpatientExamStation } from '@/composables/useOutpatientExam'
import type { OutpatientPrescriptionStation } from '@/composables/useOutpatientPrescription'
import type { AllergyStation } from '@/composables/useAllergy'
import { useEmrFullViewer } from '@/composables/useEmrFullViewer'
import { safeMessage } from '@/composables/clinicalAsync'
import { toUserErrorMessage } from '@/utils/userErrorMessage'

const props = defineProps<{
  consultationStation: ConsultationStation
  examStation: OutpatientExamStation
  prescriptionStation: OutpatientPrescriptionStation
  allergyStation: AllergyStation
  registrationId: string
  patientId: string
}>()

const emit = defineEmits<{
  (e: 'go-step', step: 'consultation' | 'exam' | 'prescription'): void
}>()

const router = useRouter()
const fullViewer = useEmrFullViewer()
const templateCode = ref('')
const recordDate = ref(todayInShanghai())

const readonly = computed(() => isConsultationReadonly(props.consultationStation.current.value?.status))
const missing = computed(() => validateConsultationForAi(props.consultationStation.form))
const visibleTemplates = computed(() =>
  templatesForConsultationTrack(props.consultationStation.templates.value, 'OUTPATIENT'))
const linkedRecordId = computed(() =>
  props.consultationStation.generation.value?.recordId
  || props.consultationStation.current.value?.emrRecordId
  || null)

const examSummaryList = computed(() => {
  const orders = props.examStation.ordersHistory.value.length
    ? props.examStation.ordersHistory.value
    : (props.examStation.currentOrder.value ? [props.examStation.currentOrder.value] : [])
  return orders
    .filter((order) => order.cancelState !== 'ALL_CANCELLED' && order.cancelState !== 'CANCELLED')
    .flatMap((order) => order.items ?? [])
    .filter((item) => item.examState !== 'CANCELLED')
    .map((item) => item.itemName || `检查项目 ${item.medicalTechnologyId}`)
})

const prescriptionSummaryList = computed(() =>
  props.prescriptionStation.prescriptions.value
    .filter((rx) => !['CANCELLED', 'VOID', 'RETURNED'].includes((rx.pharmacyStatus || '').toUpperCase()))
    .flatMap((rx) => rx.items ?? [])
    .map((item) => `${item.drugName}${item.drugUsage ? `（${item.drugUsage}）` : ''}`))

const allergyText = computed(() => {
  const profile = props.allergyStation.profile.value
  if (!profile) return '过敏史待核查'
  if (profile.allergyStatus === 'HAS_ALLERGY') {
    const names = (profile.items ?? []).filter((i) => i.status === 'CONFIRMED').map((i) => i.allergenName)
    return names.length ? `已知过敏：${names.join('、')}` : '存在已知过敏史'
  }
  if (profile.allergyStatus === 'NONE_KNOWN') return '无已知药物过敏'
  return '过敏史未核实（AI 严禁编造无过敏）'
})

watch(visibleTemplates, (list) => {
  if (!list.length) return
  if (!list.some((item) => item.code === templateCode.value)) {
    templateCode.value = list[0].code
  }
}, { immediate: true })

onMounted(() => {
  if (!props.consultationStation.templates.value.length) {
    void props.consultationStation.loadLookups().catch(() => undefined)
  }
})

onUnmounted(() => {
  fullViewer.dispose()
})

async function generateCombinedEmr() {
  if (!props.registrationId.trim()) {
    safeMessage('warning', '请先从左侧候诊队列选择患者')
    return
  }
  if (missing.value.length) {
    safeMessage('warning', `请先补全问病必填项：${missing.value.join('、')}`)
    return
  }
  const tpl = visibleTemplates.value.find((item) => item.code === templateCode.value)
  if (!tpl) {
    safeMessage('warning', '请先选择门诊病历模板')
    return
  }
  try {
    props.consultationStation.registrationId.value = props.registrationId.trim()
    await props.consultationStation.saveAndGenerate(
      tpl.code,
      tpl.recordType,
      recordDate.value || todayInShanghai(),
    )
    safeMessage('success', '已发起 AI 病历综合生成，将自动融合问病、检查与处方')
  } catch (err) {
    safeMessage('error', toUserErrorMessage(err, '生成 AI 病历失败'))
  }
}

async function cancelGeneration() {
  try {
    await props.consultationStation.cancelGeneration()
    safeMessage('success', '已取消 AI 病历生成')
  } catch (err) {
    safeMessage('error', toUserErrorMessage(err, '取消生成失败'))
  }
}

function openFullRecord(recordId: string | null) {
  if (!recordId) return
  void fullViewer.openRecord(recordId)
}

function editFullRecord() {
  const record = fullViewer.record.value
  if (!record) return
  fullViewer.close()
  void router.push({
    path: '/emr',
    query: {
      category: record.emrCategory || 'OUTPATIENT',
      registrationId: record.registrationId ?? props.registrationId,
      patientId: props.patientId,
      recordId: record.recordId,
    },
  })
}

function openEmrWorkbench() {
  const query: Record<string, string> = { category: 'OUTPATIENT' }
  if (props.registrationId.trim()) query.registrationId = props.registrationId.trim()
  if (linkedRecordId.value) query.recordId = linkedRecordId.value
  void router.push({ path: '/emr', query })
}
</script>

<template>
  <section class="emr-generate-panel section-card">
    <div class="section-title">
      <span>第 5 步 · 综合生成 AI 门诊病历</span>
      <span class="sub-hint">已完成问病、检查与开药后，一键综合生成规范门诊病历并支持签审与 Tool Calling 归档</span>
    </div>

    <div class="context-grid">
      <div class="ctx-card" :class="{ warn: missing.length > 0 }">
        <div class="ctx-head">
          <strong>1. 问病记录</strong>
          <el-button size="small" link type="primary" @click="emit('go-step', 'consultation')">返回编辑</el-button>
        </div>
        <p v-if="missing.length" class="ctx-warn">待补全：{{ missing.join('、') }}</p>
        <p v-else class="ctx-body">
          主诉：{{ consultationStation.form.chiefComplaint }}；初步诊断：{{ consultationStation.form.initialDiagnosis }}
        </p>
      </div>

      <div class="ctx-card">
        <div class="ctx-head">
          <strong>2. 检查检验（{{ examSummaryList.length }} 项）</strong>
          <el-button size="small" link type="primary" @click="emit('go-step', 'exam')">查看/补开</el-button>
        </div>
        <p class="ctx-body">
          {{ examSummaryList.length ? examSummaryList.slice(0, 4).join('、') : '本次未开具检查检验项目（可跳过）' }}
        </p>
      </div>

      <div class="ctx-card">
        <div class="ctx-head">
          <strong>3. 门诊处方（{{ prescriptionSummaryList.length }} 味药）</strong>
          <el-button size="small" link type="primary" @click="emit('go-step', 'prescription')">查看/补开</el-button>
        </div>
        <p class="ctx-body">
          {{ prescriptionSummaryList.length ? prescriptionSummaryList.slice(0, 4).join('；') : '本次未开具门诊处方（可跳过）' }}
        </p>
      </div>

      <div class="ctx-card">
        <div class="ctx-head"><strong>4. 过敏史与安全约束</strong></div>
        <p class="ctx-body">{{ allergyText }}</p>
      </div>
    </div>

    <div class="generate-bar">
      <div class="tpl-controls">
        <label for="step5-emr-template">门诊模板</label>
        <el-select
          id="step5-emr-template"
          v-model="templateCode"
          size="small"
          placeholder="选择门诊病历模板"
          :disabled="readonly"
          style="width: 200px"
        >
          <el-option v-for="item in visibleTemplates" :key="item.code" :label="item.name" :value="item.code" />
        </el-select>
        <input v-model="recordDate" class="date-input" type="date" aria-label="病历日期" :disabled="readonly" />
      </div>

      <div class="action-controls">
        <el-button
          type="primary"
          size="small"
          :loading="consultationStation.saving.value"
          :disabled="readonly || !templateCode || consultationStation.saving.value"
          @click="generateCombinedEmr"
        >
          综合生成 AI 门诊病历
        </el-button>
        <el-button
          v-if="consultationStation.generation.value && ['QUEUED', 'RUNNING'].includes(consultationStation.generation.value.status)"
          size="small"
          type="warning"
          @click="cancelGeneration"
        >
          取消生成
        </el-button>
        <el-button size="small" :disabled="!linkedRecordId" @click="openFullRecord(linkedRecordId)">
          查看完整病历与证据链
        </el-button>
        <el-button size="small" type="success" plain @click="openEmrWorkbench">
          前往电子病历签审归档
        </el-button>
      </div>
    </div>

    <div v-if="consultationStation.generation.value" class="gen-status-line" role="status">
      <span>
        当前生成状态：<strong>{{ labelOf(consultationStation.generation.value.status) }}</strong>
        <template v-if="consultationStation.generation.value.progressPercent != null">
          （{{ consultationStation.generation.value.progressPercent }}%）
        </template>
      </span>
      <el-button v-if="linkedRecordId" size="small" link type="primary" @click="openFullRecord(linkedRecordId)">
        立即查看生成结果
      </el-button>
    </div>

    <EmrFullRecordDrawer :viewer="fullViewer" @edit="editFullRecord" />
  </section>
</template>

<style scoped>
.emr-generate-panel { padding: 16px; display: flex; flex-direction: column; gap: 14px; background: var(--surface); border: 1px solid var(--border); border-radius: var(--radius-lg); }
.section-title { display: flex; flex-direction: column; gap: 4px; font-weight: 600; color: var(--text-primary); }
.sub-hint { font-size: 12px; font-weight: 400; color: var(--text-secondary); }
.context-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
.ctx-card { padding: 12px; border: 1px solid var(--border); border-radius: var(--radius-md); background: var(--surface-subtle); display: flex; flex-direction: column; gap: 6px; }
.ctx-card.warn { border-color: var(--warning); }
.ctx-head { display: flex; align-items: center; justify-content: space-between; font-size: 13px; color: var(--text-primary); }
.ctx-body { margin: 0; font-size: 12.5px; color: var(--text-secondary); line-height: 1.5; }
.ctx-warn { margin: 0; font-size: 12.5px; color: var(--warning); }
.generate-bar { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 12px; padding-top: 8px; border-top: 1px solid var(--border); }
.tpl-controls, .action-controls { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.date-input { height: 28px; padding: 0 8px; border: 1px solid var(--border); border-radius: var(--radius-sm); background: var(--surface); color: var(--text-primary); font-size: 12.5px; }
.gen-status-line { display: flex; align-items: center; justify-content: space-between; padding: 8px 12px; border-radius: var(--radius-md); background: var(--surface-subtle); font-size: 13px; color: var(--text-primary); }
@media (max-width: 820px) { .context-grid { grid-template-columns: 1fr; } }
</style>
