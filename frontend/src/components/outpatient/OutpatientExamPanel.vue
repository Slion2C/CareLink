<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import type { ExamItemCreate } from '@/api/outpatientExam'
import type { OutpatientExamStation } from '@/composables/useOutpatientExam'
import { useRolePermissions } from '@/composables/useRolePermissions'
import {
  createPayerUserIdState,
  payerUserIdForPatientChange,
} from './outpatientPanelHelpers'

const props = defineProps<{
  station: OutpatientExamStation
  registrationId: string
  patientId: string
}>()

const { canAccessOutpatientStation, canCheckInOutpatientOrder } = useRolePermissions()
const loadOrderId = ref('')
const payerState = reactive(createPayerUserIdState(props.patientId))
const cancelReason = ref('')
const currentOrder = computed(() => props.station.currentOrder.value)
const activeOrderId = computed(() => currentOrder.value?.examOrderId ?? loadOrderId.value.trim())

function onPayerInput(value: string) {
  payerState.payerUserId = value
  payerState.manuallyEdited = true
}

watch(() => props.registrationId, () => {
  props.station.resetContext()
  loadOrderId.value = ''
  cancelReason.value = ''
}, { flush: 'sync' })

watch(() => props.patientId, (next, prev) => {
  props.station.resetContext()
  loadOrderId.value = ''
  const nextPayer = payerUserIdForPatientChange(prev ?? '', next ?? '', payerState)
  payerState.payerUserId = nextPayer.payerUserId
  payerState.manuallyEdited = nextPayer.manuallyEdited
}, { flush: 'sync' })

const createForm = reactive({
  clinicalDiagnosis: '',
  items: [
    {
      medicalTechnologyId: '21',
      examType: 'INSPECTION',
      requestInfo: '排查感染',
      quantity: 1,
    },
  ] as ExamItemCreate[],
})

const QUICK_EXAMS: Array<{ id: string; type: string; name: string; info: string }> = [
  { id: '21', type: 'INSPECTION', name: '血常规', info: '排查感染' },
  { id: '35', type: 'CHECK', name: '胸部 CT', info: '排查肺部感染' },
  { id: '36', type: 'CHECK', name: '心电图', info: '常规心电图' },
]

function addQuickExam(item: { id: string; type: string; name: string; info: string }) {
  createForm.items.push({
    medicalTechnologyId: item.id,
    examType: item.type,
    requestInfo: item.info,
    quantity: 1,
  })
}

function removeItem(index: number) {
  createForm.items.splice(index, 1)
}

async function createOrder() {
  if (!canAccessOutpatientStation.value) {
    return
  }
  if (!props.registrationId.trim()) {
    ElMessage.warning('请先填写当前挂号单号')
    return
  }
  if (createForm.items.length === 0) {
    ElMessage.warning('请至少添加一个检查检验项目')
    return
  }
  try {
    const created = await props.station.createOrder(props.registrationId.trim(), {
      clinicalDiagnosis: createForm.clinicalDiagnosis.trim() || null,
      items: createForm.items.map((item) => ({
        medicalTechnologyId: item.medicalTechnologyId.trim(),
        examType: item.examType,
        requestInfo: item.requestInfo.trim(),
        quantity: Number(item.quantity ?? 1),
      })),
    })
    loadOrderId.value = created.examOrderId
    ElMessage.success('检查申请已创建')
  } catch {
    ElMessage.error(props.station.errorMessage.value || '检查申请创建失败')
  }
}

async function doLoadOrder(orderId = loadOrderId.value) {
  const id = orderId.trim()
  if (!id) {
    ElMessage.warning('请填写检查申请单号')
    return
  }
  loadOrderId.value = id
  try {
    await props.station.loadOrder(id)
  } catch {
    ElMessage.error(props.station.errorMessage.value || '检查申请加载失败')
  }
}

async function submitPayment() {
  if (!canAccessOutpatientStation.value || !activeOrderId.value) {
    return
  }
  const version = currentOrder.value?.version ?? 0
  try {
    await props.station.submitOrder(activeOrderId.value, {
      version,
      payerUserId: payerState.payerUserId.trim(),
    })
    ElMessage.success('已提交余组缴费单')
  } catch {
    ElMessage.error(props.station.errorMessage.value || '提交缴费失败')
  }
}

async function syncPayment() {
  if (!canAccessOutpatientStation.value || !activeOrderId.value) {
    return
  }
  try {
    await props.station.syncPayment(activeOrderId.value)
    ElMessage.success('已同步缴费实付状态')
  } catch {
    ElMessage.error(props.station.errorMessage.value || '缴费核验失败')
  }
}

async function cancelOrder() {
  if (!canAccessOutpatientStation.value || !activeOrderId.value) {
    return
  }
  const version = currentOrder.value?.version ?? 0
  try {
    await props.station.cancelOrder(activeOrderId.value, {
      version,
      reason: cancelReason.value.trim() || null,
    })
    ElMessage.success('检查申请已撤销')
  } catch {
    ElMessage.error(props.station.errorMessage.value || '撤销申请失败')
  }
}

async function doCheckIn(examRequestId: string) {
  if (!canCheckInOutpatientOrder.value || currentOrder.value?.payStatus !== 'PAID') {
    return
  }
  try {
    const view = await props.station.checkInRequest(examRequestId)
    ElMessage.success(`分项 ${view.examRequestId} 已签到（${view.checkInStatus}）`)
  } catch {
    ElMessage.error(props.station.errorMessage.value || '分项签到失败')
  }
}
</script>

<template>
  <div class="outpatient-panel calm-panel">
    <el-alert
      v-if="station.errorMessage.value"
      type="error"
      :closable="false"
      show-icon
      :title="station.errorMessage.value"
    />
    <div class="panel-toolbar">
      <el-input v-model="loadOrderId" placeholder="检查申请单号/ID" style="width: 200px" />
      <el-button :loading="station.loading.value" @click="doLoadOrder()">加载检查单</el-button>
      <span v-if="currentOrder" class="muted">
        当前：{{ currentOrder.examOrderNo }} · {{ currentOrder.payStatus ?? '未提交缴费' }} · v{{ currentOrder.version }}
      </span>
    </div>

    <el-card shadow="never" header="新建检查检验申请（SH-EXAM-01）">
      <el-form label-width="110px">
        <el-form-item label="临床诊断">
          <el-input v-model="createForm.clinicalDiagnosis" placeholder="如：急性支气管炎" />
        </el-form-item>
        <el-form-item label="常用项目">
          <el-button
            v-for="item in QUICK_EXAMS"
            :key="item.id"
            size="small"
            style="margin: 0 6px 6px 0"
            @click="addQuickExam(item)"
          >
            {{ item.id }} {{ item.name }}
          </el-button>
        </el-form-item>
        <el-form-item label="项目明细">
          <div class="item-list">
            <div v-for="(item, index) in createForm.items" :key="index" class="item-row">
              <el-input v-model="item.medicalTechnologyId" placeholder="项目ID" style="width: 100px" />
              <el-select v-model="item.examType" style="width: 130px">
                <el-option label="检查 CHECK" value="CHECK" />
                <el-option label="检验 INSPECTION" value="INSPECTION" />
              </el-select>
              <el-input v-model="item.requestInfo" placeholder="检查目的" style="flex: 1; min-width: 180px" />
              <el-input-number v-model="item.quantity" :min="0.001" :step="1" style="width: 120px" />
              <el-button link type="danger" @click="removeItem(index)">移除</el-button>
            </div>
            <el-button link type="primary" @click="createForm.items.push({ medicalTechnologyId: '', examType: 'CHECK', requestInfo: '', quantity: 1 })">
              添加明细
            </el-button>
          </div>
        </el-form-item>
        <el-form-item>
          <el-button
            type="primary"
            :loading="station.submitting.value"
            :disabled="!canAccessOutpatientStation || station.submitting.value"
            @click="createOrder"
          >
            创建检查申请
          </el-button>
        </el-form-item>
      </el-form>
    </el-card>

    <el-card shadow="never" header="提交缴费 / 同步实付 / 撤销">
      <div class="panel-toolbar">
        <el-input
          :model-value="payerState.payerUserId"
          placeholder="付款人账号 payerUserId"
          style="width: 200px"
          @update:model-value="onPayerInput"
        />
        <el-button
          type="primary"
          :disabled="!canAccessOutpatientStation || !activeOrderId || station.submitting.value"
          @click="submitPayment"
        >
          提交余组缴费单
        </el-button>
        <el-button
          type="success"
          :disabled="!canAccessOutpatientStation || !activeOrderId || station.submitting.value"
          @click="syncPayment"
        >
          同步缴费并推送李组
        </el-button>
        <el-input v-model="cancelReason" placeholder="撤销原因" style="width: 180px" />
        <el-button
          type="danger"
          :disabled="!canAccessOutpatientStation || !activeOrderId || station.submitting.value"
          @click="cancelOrder"
        >
          撤单 / 退费
        </el-button>
      </div>
    </el-card>

    <el-card v-if="currentOrder" shadow="never" header="检查申请详情">
      <el-descriptions :column="3" border size="small">
        <el-descriptions-item label="申请号">{{ currentOrder.examOrderNo }}</el-descriptions-item>
        <el-descriptions-item label="患者">{{ currentOrder.patientId }}</el-descriptions-item>
        <el-descriptions-item label="总金额">{{ currentOrder.totalAmount }}</el-descriptions-item>
        <el-descriptions-item label="缴费单号">{{ currentOrder.payOrderNo ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="支付状态">{{ currentOrder.payStatus ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="撤销状态">{{ currentOrder.cancelState }}</el-descriptions-item>
        <el-descriptions-item label="全部完成">{{ currentOrder.allDone ? '是' : '否' }}</el-descriptions-item>
        <el-descriptions-item label="AI 建议">{{ currentOrder.adviceStatus }}</el-descriptions-item>
        <el-descriptions-item label="版本">{{ currentOrder.version }}</el-descriptions-item>
      </el-descriptions>
      <el-table :data="currentOrder.items" border size="small" style="margin-top: 10px">
        <el-table-column prop="examRequestId" label="分项ID" width="100" />
        <el-table-column prop="medicalTechnologyId" label="项目ID" width="90" />
        <el-table-column prop="examType" label="类型" width="110" />
        <el-table-column prop="itemName" label="项目名称" width="130" />
        <el-table-column prop="examState" label="业务状态" width="110" />
        <el-table-column prop="checkInStatus" label="签到状态" width="130" />
        <el-table-column prop="equipmentId" label="设备" width="80" />
        <el-table-column prop="assignReason" label="分诊原因" />
        <el-table-column prop="examResult" label="执行结果" />
        <el-table-column prop="resultFileId" label="报告文件ID" width="110" />
        <el-table-column prop="finishTime" label="完成时间" width="180" />
        <el-table-column label="签到">
          <template #default="{ row }">
            <el-button
              size="small"
              type="primary"
              :disabled="!canCheckInOutpatientOrder || currentOrder.payStatus !== 'PAID' || row.checkInStatus === 'CHECKED_IN'"
              @click="doCheckIn(row.examRequestId)"
            >
              分项签到
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-card v-if="station.ordersHistory.value.length > 0" shadow="never" header="本次会话检查单">
      <el-table :data="station.ordersHistory.value" border size="small">
        <el-table-column prop="examOrderId" label="ID" width="110" />
        <el-table-column prop="examOrderNo" label="申请号" />
        <el-table-column prop="payStatus" label="支付状态" width="130" />
        <el-table-column prop="cancelState" label="撤销状态" width="110" />
        <el-table-column label="操作" width="100">
          <template #default="{ row }">
            <el-button size="small" @click="doLoadOrder(row.examOrderId)">查看</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-alert
      v-if="station.lastCheckIn.value"
      type="success"
      :closable="false"
      :title="`最近分项签到：${station.lastCheckIn.value.examRequestId}（${station.lastCheckIn.value.checkInStatus}）`"
    />
  </div>
</template>

<style scoped>
.outpatient-panel { display: flex; flex-direction: column; gap: 16px; }
.panel-toolbar { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.item-list { display: flex; flex-direction: column; gap: 8px; width: 100%; }
.item-row { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
.muted { color: var(--muted, #6b7280); font-size: 12px; font-family: var(--font-mono); }
.calm-panel :deep(.el-card) {
  border-color: var(--border);
  border-radius: var(--radius-lg);
  box-shadow: none;
  background: var(--surface);
}
.calm-panel :deep(.el-card__header) {
  padding: 14px 18px;
  border-bottom-color: var(--border);
  color: var(--fg);
  font-size: 14px;
  font-weight: 600;
}
.calm-panel :deep(.el-card__body) { padding: 14px 18px 18px; }
.calm-panel :deep(.el-table th) {
  background: var(--fg-soft);
  color: var(--muted);
  font-size: 11px;
  font-weight: 600;
}
.calm-panel :deep(.el-descriptions__content),
.calm-panel :deep(.el-table td .cell) { font-variant-numeric: tabular-nums; }
.calm-panel :deep(.el-tag) { border-radius: 999px; }
.calm-panel :deep(.el-button) { border-radius: var(--radius-md); }
</style>
