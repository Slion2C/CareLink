<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { labelOf } from '@/utils/labels'
import { toUserErrorMessage } from '@/utils/userErrorMessage'
import { DEPARTMENT_OPTIONS, DOCTOR_OPTIONS } from '@/utils/clinicalDictionaries'
import {
  completeMockExamRequest,
  fetchMockScenarios,
  markMockPayOrderPaid,
  resetMockDemoData,
  simulateMockPatientArrival,
  triggerMockPharmacyEvent,
  type MockScenarios,
} from '@/api/demoMock'

const props = defineProps<{
  modelValue: boolean
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
}>()

const scenarios = ref<MockScenarios | null>(null)
const loadingScenarios = ref(false)
const actionKey = ref('')
const errorMessage = ref('')

const arrival = reactive({
  doctorId: '3001',
  departmentId: '1001',
  patientId: '10001',
  autoCheckIn: true,
})

// 到院模拟选择器：医生/科室字典 + 今日队列与过敏样本患者，显示名称提交编号
const arrivalPatientOptions = computed(() => {
  const map = new Map<string, string>()
  for (const row of scenarios.value?.outpatientQueue ?? []) {
    map.set(row.patientId, `患者 ${row.patientId} · 排队号 #${row.queueNo ?? '—'}`)
  }
  for (const hint of scenarios.value?.patientHints ?? []) {
    if (!map.has(hint.patientId)) map.set(hint.patientId, `患者 ${hint.patientId} · ${hint.label}`)
  }
  if (!map.has(arrival.patientId)) map.set(arrival.patientId, `患者 ${arrival.patientId}`)
  return [...map.entries()].map(([value, label]) => ({ value, label }))
})
const payOrderNo = ref('')
const examRequestId = ref('')
const examResult = ref('白细胞计数 11.2×10^9/L，轻度升高')
const prescriptionNo = ref('')

const PHARMACY_ACTIONS: Array<{ label: string; status: string; tone: 'primary' | 'success' | 'warning' | 'danger' | 'info' }> = [
  { label: '叫号', status: 'CALLED', tone: 'info' },
  { label: '审方', status: 'REVIEWED', tone: 'primary' },
  { label: '待缴费', status: 'WAIT_PAY', tone: 'warning' },
  { label: '发药', status: 'DISPENSED', tone: 'success' },
  { label: '模拟缺药退回', status: 'RETURNED', tone: 'danger' },
]

watch(() => props.modelValue, (open) => {
  if (open) {
    void loadScenarios()
  }
})

async function loadScenarios() {
  loadingScenarios.value = true
  errorMessage.value = ''
  try {
    scenarios.value = await fetchMockScenarios()
  } catch (error) {
    errorMessage.value = toUserErrorMessage(error, '联调场景加载失败')
  } finally {
    loadingScenarios.value = false
  }
}

async function runAction(key: string, action: () => Promise<void>) {
  if (actionKey.value) {
    return
  }
  actionKey.value = key
  errorMessage.value = ''
  try {
    await action()
  } catch (error) {
    const message = toUserErrorMessage(error, '联调操作失败')
    errorMessage.value = message
    ElMessage.error(message)
  } finally {
    actionKey.value = ''
  }
}

async function simulateArrival() {
  await runAction('arrival', async () => {
    const view = await simulateMockPatientArrival({
      doctorId: arrival.doctorId.trim() || '3001',
      departmentId: arrival.departmentId.trim() || '1001',
      patientId: arrival.patientId.trim() || '10001',
      autoCheckIn: arrival.autoCheckIn,
    })
    ElMessage.success(`已模拟新患者到院：挂号 ${view.registrationId}（${labelOf(view.status)}）`)
    await loadScenarios()
  })
}

async function resetQueue() {
  await runAction('reset', async () => {
    scenarios.value = await resetMockDemoData()
    ElMessage.success('今日候诊队列已重置')
  })
}

async function simulatePay() {
  const orderNo = payOrderNo.value.trim()
  if (!orderNo) {
    ElMessage.warning('请从缴费单复制缴费单号')
    return
  }
  await runAction('pay', async () => {
    const view = await markMockPayOrderPaid(orderNo)
    ElMessage.success(`支付单 ${view.payOrderNo} 已模拟支付（${labelOf(view.status)}）`)
  })
}

async function simulateExamComplete() {
  const requestId = examRequestId.value.trim()
  if (!requestId) {
    ElMessage.warning('请从检查单详情复制检查分项编号')
    return
  }
  await runAction('exam', async () => {
    const view = await completeMockExamRequest(requestId, {
      examResult: examResult.value.trim() || undefined,
    })
    ElMessage.success(`检查分项已推进到${labelOf(view.examState)}`)
  })
}

async function simulatePharmacy(status: string) {
  const no = prescriptionNo.value.trim()
  if (!no) {
    ElMessage.warning('请从处方列表复制处方号')
    return
  }
  await runAction(`rx-${status}`, async () => {
    const view = await triggerMockPharmacyEvent(no, {
      pharmacyStatus: status,
      returnReason: status === 'RETURNED' ? '药品缺货退回' : undefined,
    })
    ElMessage.success(`处方 ${view.prescriptionNo} 药房状态已推进到${labelOf(view.pharmacyStatus)}`)
  })
}

function updateVisible(value: boolean) {
  emit('update:modelValue', value)
}
</script>

<template>
  <el-drawer
    :model-value="modelValue"
    title="联调工具 · 本地模拟回调"
    size="580px"
    append-to-body
    @update:model-value="updateVisible"
  >
    <div class="sandbox">
      <div class="sandbox__intro">
        <span class="eyebrow">仅开发环境</span>
        <p>仅开发环境可见，用于模拟支付、患者到院签到与检查/药房回调。</p>
      </div>

      <div v-if="errorMessage" class="alert alert-danger" role="alert">{{ errorMessage }}</div>

      <section class="sandbox-section">
        <div class="sandbox-section__head">
          <div>
            <h3>今日联调速查</h3>
            <span>今日挂号、患者过敏档案与常用项目</span>
          </div>
          <el-button size="small" :loading="loadingScenarios" @click="loadScenarios">刷新场景</el-button>
        </div>

        <div class="sandbox-metrics">
          <span>今日挂号 <b class="calm-mono">{{ scenarios?.outpatientQueue?.length ?? 0 }}</b></span>
          <span>过敏样本患者 <b class="calm-mono">{{ scenarios?.patientHints?.length ?? 0 }}</b></span>
        </div>

        <div v-if="scenarios?.outpatientQueue?.length" class="queue-hints">
          <div v-for="row in scenarios.outpatientQueue" :key="`${row.registrationId}-${row.doctorId}`" class="queue-hint-row">
            <strong class="calm-mono">{{ row.registrationId }}</strong>
            <span>患者编号 {{ row.patientId }} · 医生编号 {{ row.doctorId }}</span>
            <span>#{{ row.queueNo ?? '—' }}</span>
            <span class="status-tag" :class="row.status === 'CHECKED_IN' || row.status === 'IN_PROGRESS' ? 'treating' : 'wait'">
              {{ labelOf(row.status) }}
            </span>
            <span class="allergy-hint">{{ row.allergyLabel }}</span>
          </div>
        </div>
        <p v-else class="sandbox-empty">暂无今日挂号，可点击「重置今日队列」初始化。</p>

        <div class="hint-grid">
          <div v-for="hint in scenarios?.patientHints ?? []" :key="hint.patientId" class="hint-item">
            <strong class="calm-mono">{{ hint.patientId }}</strong>
            <span>{{ hint.label }}</span>
          </div>
        </div>

        <div class="quick-groups">
          <div>
            <span class="quick-label">常用检查</span>
            <span v-for="item in scenarios?.quickExams ?? []" :key="item.id" class="quick-chip">
              {{ item.id }} {{ item.name }}
            </span>
          </div>
          <div>
            <span class="quick-label">常用药品</span>
            <span v-for="item in scenarios?.quickDrugs ?? []" :key="item.id" class="quick-chip">
              {{ item.id }} {{ item.name }}
            </span>
          </div>
        </div>

        <div class="sandbox-form-row">
          <el-select v-model="arrival.doctorId" size="small" filterable placeholder="选择医生" style="width: 170px">
            <el-option v-for="item in DOCTOR_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
          <el-select v-model="arrival.departmentId" size="small" filterable placeholder="选择科室" style="width: 130px">
            <el-option v-for="item in DEPARTMENT_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
          <el-select v-model="arrival.patientId" size="small" filterable placeholder="选择患者" style="width: 220px">
            <el-option v-for="item in arrivalPatientOptions" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
          <el-checkbox v-model="arrival.autoCheckIn" size="small">自动签到</el-checkbox>
        </div>
        <div class="sandbox-actions">
          <el-button size="small" type="primary" :loading="actionKey === 'arrival'" @click="simulateArrival">
            模拟新患者到院签到
          </el-button>
          <el-button size="small" :loading="actionKey === 'reset'" @click="resetQueue">
            重置今日队列
          </el-button>
        </div>
      </section>

      <section class="sandbox-section">
        <div class="sandbox-section__head">
          <div>
            <h3>模拟患者支付</h3>
            <span>本地支付模拟</span>
          </div>
        </div>
        <div class="sandbox-form-row">
          <el-input v-model="payOrderNo" size="small" placeholder="从缴费单复制缴费单号" />
          <el-button size="small" type="primary" :loading="actionKey === 'pay'" @click="simulatePay">
            模拟患者支付完成
          </el-button>
        </div>
      </section>

      <section class="sandbox-section">
        <div class="sandbox-section__head">
          <div>
            <h3>模拟检查回调</h3>
            <span>按真实状态机推进为已完成</span>
          </div>
        </div>
        <div class="sandbox-form-row">
          <el-input v-model="examRequestId" size="small" placeholder="从检查单详情复制分项编号" style="width: 180px" />
        </div>
        <el-input
          v-model="examResult"
          type="textarea"
          :rows="2"
          placeholder="检查结果文本"
          style="margin: 8px 0"
        />
        <el-button size="small" type="primary" :loading="actionKey === 'exam'" @click="simulateExamComplete">
          模拟检查完成
        </el-button>
      </section>

      <section class="sandbox-section">
        <div class="sandbox-section__head">
          <div>
            <h3>模拟药房回调</h3>
            <span>按真实状态机推进处方状态</span>
          </div>
        </div>
        <div class="sandbox-form-row">
          <el-input v-model="prescriptionNo" size="small" placeholder="从处方列表复制处方号" />
        </div>
        <div class="sandbox-actions">
          <el-button
            v-for="action in PHARMACY_ACTIONS"
            :key="action.status"
            size="small"
            :type="action.tone"
            :loading="actionKey === `rx-${action.status}`"
            @click="simulatePharmacy(action.status)"
          >
            {{ action.label }}
          </el-button>
        </div>
      </section>
    </div>
  </el-drawer>
</template>

<style scoped>
.sandbox {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.sandbox__intro {
  padding: 12px 14px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--accent-light);
}

.sandbox__intro p {
  margin: 6px 0 0;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.5;
}

.sandbox-section {
  padding: 14px 16px;
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  background: var(--surface);
}

.sandbox-section__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 10px;
}

.sandbox-section__head h3 {
  margin: 0;
  font: 600 14px/1.3 var(--font-display);
}

.sandbox-section__head span {
  display: block;
  margin-top: 3px;
  color: var(--muted);
  font-size: 11px;
}

.sandbox-metrics {
  display: flex;
  gap: 14px;
  margin-bottom: 8px;
  color: var(--muted);
  font-size: 11px;
}

.sandbox-metrics b {
  color: var(--fg);
}

.queue-hints {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 190px;
  overflow-y: auto;
  margin-bottom: 10px;
}

.queue-hint-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  padding: 6px 8px;
  border-radius: 8px;
  background: var(--bg);
  font-size: 11px;
  color: var(--muted);
}

.queue-hint-row strong {
  color: var(--fg);
}

.allergy-hint {
  margin-left: auto;
  color: var(--danger);
}

.hint-grid {
  display: grid;
  grid-template-columns: 1fr;
  gap: 6px;
  margin-bottom: 10px;
}

.hint-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 8px;
  border: 1px dashed var(--border);
  border-radius: 8px;
  font-size: 11px;
  color: var(--muted);
}

.hint-item strong {
  color: var(--fg);
}

.quick-groups {
  display: grid;
  gap: 6px;
  margin-bottom: 10px;
  font-size: 11px;
}

.quick-label {
  display: inline-block;
  margin-right: 6px;
  color: var(--muted);
}

.quick-chip {
  display: inline-block;
  margin: 0 4px 4px 0;
  padding: 2px 7px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent);
}

.sandbox-form-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 8px;
}

.sandbox-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.sandbox-empty {
  margin: 0 0 8px;
  color: var(--muted);
  font-size: 12px;
}
</style>
