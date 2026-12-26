<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { fmtDateTime, labelOf } from '@/utils/labels'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ApiError } from '@/api/client'
import type { ExamCatalogItem, ExamItemCreate } from '@/api/outpatientExam'
import type { OutpatientExamStation } from '@/composables/useOutpatientExam'
import { InpatientErrorCode } from '@/types/api'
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

// 选中患者/挂号变化（含刷新、重登后带挂号进入）时从后端恢复本挂号检查单列表，
let restoreSeq = 0
async function restoreOrders() {
  const regId = props.registrationId.trim()
  const seq = ++restoreSeq
  if (!regId) return
  try {
    await props.station.loadByRegistration(regId)
    if (seq !== restoreSeq || props.registrationId.trim() !== regId) return
    loadOrderId.value = props.station.currentOrder.value?.examOrderId ?? ''
  } catch {
    if (seq === restoreSeq) {
      ElMessage.error(props.station.errorMessage.value || '检查单列表恢复失败')
    }
  }
}

watch(() => props.registrationId, () => {
  props.station.resetContext()
  loadOrderId.value = ''
  cancelReason.value = ''
  void restoreOrders()
}, { flush: 'sync' })

watch(() => props.patientId, (next, prev) => {
  const nextPayer = payerUserIdForPatientChange(prev ?? '', next ?? '', payerState)
  payerState.payerUserId = nextPayer.payerUserId
  payerState.manuallyEdited = nextPayer.manuallyEdited
}, { flush: 'sync' })

const createForm = reactive({
  clinicalDiagnosis: '',
  items: [] as ExamItemCreate[],
})

const catalogType = ref('')
const catalogKeyword = ref('')
const submitBlockMessage = ref('')

const filteredCatalogItems = computed(() => {
  const type = catalogType.value
  const keyword = catalogKeyword.value.trim().toLowerCase()
  return props.station.catalogItems.value.filter((item) => {
    if (type && item.techType !== type) {
      return false
    }
    if (!keyword) {
      return true
    }
    return item.techName.toLowerCase().includes(keyword)
      || item.medicalTechnologyId.toLowerCase().includes(keyword)
  })
})

const unavailableCatalogIds = computed(() => new Set(
  props.station.catalogItems.value
    .filter((item) => item.orderable === false)
    .map((item) => item.medicalTechnologyId),
))

const hasUnavailableDetails = computed(() =>
  createForm.items.some((row) => unavailableCatalogIds.value.has(row.medicalTechnologyId)),
)

onMounted(() => {
  void props.station.loadCatalog({ enabled: true, page: 1, size: 50 })
  void restoreOrders()
})

function unavailableLabel(reason: string | null | undefined) {
  if (reason === 'ALL_EQUIPMENT_MAINTENANCE') {
    return '不可开 · 仪器全部维修'
  }
  if (reason === 'NO_EQUIPMENT') {
    return '不可开 · 无可用仪器'
  }
  if (reason === 'DISABLED') {
    return '不可开 · 项目已停用'
  }
  return reason ? `不可开 · ${labelOf(reason)}` : '不可开 · 暂不可用'
}

async function refreshCatalog() {
  await props.station.loadCatalog({ enabled: true, page: 1, size: 50 })
}

function isCatalogSelected(item: ExamCatalogItem) {
  return createForm.items.some((row) => row.medicalTechnologyId === item.medicalTechnologyId)
}

function toggleCatalogItem(item: ExamCatalogItem) {
  if (!item.orderable || item.enabled === false) {
    return
  }
  const index = createForm.items.findIndex((row) => row.medicalTechnologyId === item.medicalTechnologyId)
  if (index >= 0) {
    createForm.items.splice(index, 1)
    return
  }
  createForm.items.push({
    medicalTechnologyId: item.medicalTechnologyId,
    examType: item.techType,
    requestInfo: item.techType === 'CHECK' ? '常规检查' : '常规检验',
    quantity: 1,
  })
}

function onCatalogItemChange(item: ExamItemCreate) {
  const catalog = props.station.catalogItems.value
    .find((row) => row.medicalTechnologyId === item.medicalTechnologyId)
  if (catalog) item.examType = catalog.techType
}

function catalogItemName(id: string) {
  return props.station.catalogItems.value
    .find((item) => item.medicalTechnologyId === id)?.techName ?? '自定义项目'
}

function removeUnavailableItems() {
  const blocked = unavailableCatalogIds.value
  for (let i = createForm.items.length - 1; i >= 0; i -= 1) {
    if (blocked.has(createForm.items[i].medicalTechnologyId)) {
      createForm.items.splice(i, 1)
    }
  }
  submitBlockMessage.value = ''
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
  submitBlockMessage.value = ''
  const blockedRows = createForm.items.filter((row) =>
    unavailableCatalogIds.value.has(row.medicalTechnologyId))
  if (blockedRows.length > 0) {
    const blockedNames = blockedRows
      .map((row) => `${catalogItemName(row.medicalTechnologyId)}(${row.medicalTechnologyId})`)
      .join('、')
    const message = `明细包含当前不可开项目：${blockedNames}，请先移除不可开明细`
    submitBlockMessage.value = message
    ElMessage.warning(message)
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
    // 医生确认开单后系统自动生成待缴费单，缴费由患者完成，医生不参与缴费动作。
    await props.station.submitOrder(created.examOrderId, {
      version: created.version,
      payerUserId: props.patientId.trim(),
    })
    ElMessage.success('检查申请已确认，待患者缴费')
  } catch (error) {
    const fallback = props.station.errorMessage.value || '检查申请创建失败'
    const message = error instanceof ApiError ? (error.message || fallback) : fallback
    submitBlockMessage.value = message
    ElMessage.error(message)
    if (error instanceof ApiError
      && (error.code === InpatientErrorCode.STATE_CONFLICT
        || error.code === InpatientErrorCode.INVALID_PARAMETER)) {
      await props.station.loadCatalog({ enabled: true, page: 1, size: 50 })
    }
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
    ElMessage.success('已提交缴费单')
  } catch {
    ElMessage.error(props.station.errorMessage.value || '提交缴费失败')
  }
}

async function syncPayment() {
  if (!canAccessOutpatientStation.value || !activeOrderId.value || props.station.submitting.value) {
    return
  }
  try {
    const view = await props.station.syncPayment(activeOrderId.value)
    if (view.payStatus === 'PAID') {
      ElMessage.success('缴费核验完成：已缴费，可进行分项签到')
    } else {
      ElMessage.warning(`缴费核验完成：当前${labelOf(view.payStatus)}，患者缴费后可再次核验`)
    }
  } catch {
    ElMessage.error(props.station.errorMessage.value || '缴费核验失败')
  }
}

const canSyncPayment = computed(() =>
  canAccessOutpatientStation.value
  && Boolean(activeOrderId.value)
  && Boolean(currentOrder.value?.payOrderNo)
  && currentOrder.value?.payStatus !== 'PAID'
  && currentOrder.value?.cancelState !== 'CANCELLED'
  && !props.station.submitting.value)

async function cancelOrder() {
  if (!canAccessOutpatientStation.value || !activeOrderId.value) {
    return
  }
  if (!cancelReason.value.trim()) {
    ElMessage.warning('请填写撤销原因，如项目开错')
    return
  }
  const paid = currentOrder.value?.payStatus === 'PAID'
  try {
    await ElMessageBox.confirm(
      paid ? '患者已缴费，撤单将同步发起退费，确认撤销？' : '确认撤销这张检查申请？撤销后需重新开单。',
      '撤单确认',
      { confirmButtonText: '确认撤单', cancelButtonText: '返回', type: 'warning' },
    )
  } catch {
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
    ElMessage.success(`检查分项已签到（${labelOf(view.checkInStatus)}）`)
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
      <el-select
        v-model="loadOrderId"
        filterable
        allow-create
        default-first-option
        placeholder="选择本挂号检查单"
        style="width: 260px"
        @change="(value: string) => value && doLoadOrder(value)"
      >
        <el-option
          v-for="row in station.ordersHistory.value"
          :key="row.examOrderId"
          :label="`${row.examOrderNo} · ${row.payStatus ? labelOf(row.payStatus) : '未提交缴费'}`"
          :value="row.examOrderId"
        />
      </el-select>
      <el-button :loading="station.loading.value" @click="doLoadOrder()">加载检查单</el-button>
      <el-button :loading="station.loading.value" :disabled="!registrationId.trim()" @click="restoreOrders">
        刷新本挂号检查单
      </el-button>
      <span v-if="currentOrder" class="muted">
        当前：{{ currentOrder.examOrderNo }} · {{ currentOrder.payStatus ? labelOf(currentOrder.payStatus) : '未提交缴费' }}
      </span>
    </div>

    <el-card shadow="never" header="新建检查检验申请">
      <el-form label-width="110px">
        <el-form-item label="临床诊断">
          <el-input v-model="createForm.clinicalDiagnosis" placeholder="如：急性支气管炎" />
        </el-form-item>
        <el-form-item label="检查项目目录">
          <div class="catalog-toolbar">
            <el-radio-group v-model="catalogType" size="small">
              <el-radio-button value="">全部</el-radio-button>
              <el-radio-button value="CHECK">检查</el-radio-button>
              <el-radio-button value="INSPECTION">检验</el-radio-button>
            </el-radio-group>
            <el-input
              v-model="catalogKeyword"
              placeholder="搜索项目名称 / 编号"
              clearable
              style="width: 200px"
            />
            <el-button
              size="small"
              :loading="station.catalogLoading.value"
              @click="refreshCatalog"
            >
              刷新可开状态
            </el-button>
          </div>
          <p v-if="station.catalogError.value" class="catalog-error">
            {{ station.catalogError.value }}
          </p>
          <div class="quick-list" role="listbox" aria-label="检查检验项目目录">
            <button
              v-for="item in filteredCatalogItems"
              :key="item.medicalTechnologyId"
              type="button"
              class="quick-row"
              :class="{ selected: isCatalogSelected(item), 'quick-row--disabled': !item.orderable }"
              :aria-selected="isCatalogSelected(item)"
              :disabled="!item.orderable"
              @click="toggleCatalogItem(item)"
            >
              <span class="quick-check">{{ isCatalogSelected(item) ? '✓' : '' }}</span>
              <span class="quick-name">{{ item.techName }}</span>
              <el-tag size="small" :type="item.techType === 'CHECK' ? 'warning' : 'success'">
                {{ item.techType === 'CHECK' ? '检查' : '检验' }}
              </el-tag>
              <span v-if="item.orderable" class="quick-open">可开</span>
              <span v-else class="quick-unavailable">{{ unavailableLabel(item.unavailableReason) }}</span>
              <span class="quick-price">¥{{ item.techPrice }}</span>
            </button>
            <p
              v-if="!station.catalogLoading.value && filteredCatalogItems.length === 0"
              class="muted"
            >
              暂无可展示的检查检验项目
            </p>
          </div>
        </el-form-item>
        <el-form-item label="项目明细">
          <div class="item-list">
            <div class="item-head" aria-hidden="true">
              <span>项目</span><span>类型</span><span>检查目的</span><span>数量</span><span />
            </div>
            <div v-for="(item, index) in createForm.items" :key="index" class="item-row">
              <el-select
                v-model="item.medicalTechnologyId"
                filterable
                placeholder="选择检查/检验项目"
                style="width: 220px"
                @change="onCatalogItemChange(item)"
              >
                <el-option
                  v-for="catalog in station.catalogItems.value"
                  :key="catalog.medicalTechnologyId"
                  :label="`${catalog.techName} · ¥${catalog.techPrice}`"
                  :value="catalog.medicalTechnologyId"
                  :disabled="!catalog.orderable"
                />
              </el-select>
              <el-select v-model="item.examType" style="width: 130px">
                <el-option label="检查" value="CHECK" />
                <el-option label="检验" value="INSPECTION" />
              </el-select>
              <el-input v-model="item.requestInfo" placeholder="检查目的" style="flex: 1; min-width: 180px" />
              <el-input-number v-model="item.quantity" :min="0.001" :step="1" style="width: 120px" />
              <el-button link type="danger" @click="removeItem(index)">移除</el-button>
            </div>
            <div class="item-actions">
              <el-button
                link
                type="primary"
                @click="createForm.items.push({ medicalTechnologyId: '', examType: 'CHECK', requestInfo: '', quantity: 1 })"
              >
                添加明细
              </el-button>
              <el-button
                link
                type="warning"
                :disabled="!hasUnavailableDetails"
                @click="removeUnavailableItems"
              >
                移除不可开明细
              </el-button>
            </div>
          </div>
        </el-form-item>
        <el-alert
          v-if="submitBlockMessage"
          type="error"
          :closable="false"
          show-icon
          :title="submitBlockMessage"
        />
        <el-form-item>
          <el-button
            type="primary"
            :loading="station.submitting.value"
            :disabled="!canAccessOutpatientStation || station.submitting.value"
            @click="createOrder"
          >
            确认开单
          </el-button>
        </el-form-item>
      </el-form>
    </el-card>

    <el-card shadow="never" header="缴费状态">
      <div class="panel-toolbar">
        <el-tag v-if="currentOrder" :type="currentOrder.payStatus === 'PAID' ? 'success' : 'warning'">
          {{ currentOrder.payStatus === 'PAID' ? '已缴费' : '待患者缴费' }}
        </el-tag>
        <span v-else class="muted">确认开单后系统自动生成待缴费单</span>
        <el-button
          type="primary"
          :loading="station.submitting.value"
          :disabled="!canSyncPayment"
          @click="syncPayment"
        >
          核验缴费
        </el-button>
        <span v-if="currentOrder && currentOrder.payStatus !== 'PAID'" class="muted">
          患者缴费后点击「核验缴费」同步实付状态，核验为已缴费后可分项签到
        </span>
        <span v-else-if="currentOrder?.payStatus === 'PAID'" class="muted">已缴费，可在下方详情进行分项签到</span>
        <el-button :disabled="!activeOrderId" @click="doLoadOrder()">刷新状态</el-button>
        <el-input v-model="cancelReason" placeholder="撤销原因" style="width: 180px" />
        <el-button
          type="danger"
          :disabled="!canAccessOutpatientStation || !activeOrderId || station.submitting.value || currentOrder?.cancelState === 'CANCELLED' || currentOrder?.allDone"
          @click="cancelOrder"
        >
          撤单 / 退费
        </el-button>
      </div>
    </el-card>

    <el-card v-if="currentOrder" shadow="never" header="检查申请详情">
      <el-descriptions :column="3" border size="small">
        <el-descriptions-item label="申请号">{{ currentOrder.examOrderNo }}</el-descriptions-item>
        <el-descriptions-item label="患者编号">{{ currentOrder.patientId }}</el-descriptions-item>
        <el-descriptions-item label="总金额">{{ currentOrder.totalAmount }}</el-descriptions-item>
        <el-descriptions-item label="缴费单号">{{ currentOrder.payOrderNo ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="支付状态">{{ currentOrder.payStatus ? labelOf(currentOrder.payStatus) : '未提交缴费' }}</el-descriptions-item>
        <el-descriptions-item label="撤销状态">{{ labelOf(currentOrder.cancelState) }}</el-descriptions-item>
        <el-descriptions-item label="全部完成">{{ currentOrder.allDone ? '是' : '否' }}</el-descriptions-item>
        <el-descriptions-item label="AI 建议">{{ labelOf(currentOrder.adviceStatus) }}</el-descriptions-item>
        <el-descriptions-item label="申请时间">{{ fmtDateTime(currentOrder.createdAt) }}</el-descriptions-item>
      </el-descriptions>
      <el-table :data="currentOrder.items" border size="small" style="margin-top: 10px">
        <el-table-column prop="itemName" label="项目名称" width="150" />
        <el-table-column label="类型" width="90"><template #default="{ row }">{{ labelOf(row.examType) }}</template></el-table-column>
        <el-table-column label="业务状态" width="110"><template #default="{ row }">{{ labelOf(row.examState) }}</template></el-table-column>
        <el-table-column label="签到状态" width="110"><template #default="{ row }">{{ labelOf(row.checkInStatus) }}</template></el-table-column>
        <el-table-column label="设备" width="90"><template #default="{ row }">{{ row.equipmentId ? '已分配' : '待分配' }}</template></el-table-column>
        <el-table-column prop="assignReason" label="分诊原因" />
        <el-table-column label="执行结果"><template #default="{ row }">{{ row.examResult ? labelOf(row.examResult) : '—' }}</template></el-table-column>
        <el-table-column label="检查报告" width="100"><template #default="{ row }">{{ row.resultFileId ? '已出具' : '未出具' }}</template></el-table-column>
        <el-table-column label="完成时间" width="160"><template #default="{ row }">{{ fmtDateTime(row.finishTime) }}</template></el-table-column>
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

    <el-card shadow="never" header="本挂号检查单">
      <p v-if="station.ordersHistory.value.length === 0" class="muted">
        {{ registrationId.trim() ? '本挂号暂无检查单，确认开单后在此恢复展示' : '请先选择患者/挂号' }}
      </p>
      <el-table v-else :data="station.ordersHistory.value" border size="small">
        <el-table-column prop="examOrderNo" label="申请号" />
        <el-table-column label="申请时间" width="160"><template #default="{ row }">{{ fmtDateTime(row.createdAt) }}</template></el-table-column>
        <el-table-column label="支付状态" width="130"><template #default="{ row }">{{ row.payStatus ? labelOf(row.payStatus) : '未提交缴费' }}</template></el-table-column>
        <el-table-column label="撤销状态" width="110"><template #default="{ row }">{{ labelOf(row.cancelState) }}</template></el-table-column>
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
      :title="`最近分项签到：${labelOf(station.lastCheckIn.value.checkInStatus)}`"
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
.catalog-toolbar { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; width: 100%; margin-bottom: 8px; }
.catalog-error { width: 100%; margin: 0 0 8px; color: var(--danger); font-size: 12px; }
.quick-list { display: grid; gap: 6px; width: 100%; }
.quick-row {
  display: flex; align-items: center; gap: 10px; width: 100%; padding: 9px 12px;
  border: 1px solid var(--border); border-radius: 10px; background: var(--bg);
  color: var(--fg); cursor: pointer; text-align: left;
}
.quick-row.selected { border-color: var(--accent); background: var(--accent-soft); }
.quick-row--disabled,
.quick-row:disabled {
  cursor: not-allowed; opacity: 0.62; background: var(--fg-soft);
}
.quick-check {
  display: grid; place-items: center; width: 18px; height: 18px; flex: none;
  border: 1px solid var(--border); border-radius: 5px; color: var(--accent); font-size: 12px;
}
.quick-row.selected .quick-check { border-color: var(--accent); background: var(--surface); }
.quick-name { font-weight: 600; font-size: 13px; }
.quick-open { color: var(--success, #15803d); font-size: 12px; font-weight: 600; }
.quick-unavailable { color: var(--warning, #b4690e); font-size: 12px; font-weight: 600; }
.quick-price { color: var(--muted); font-size: 12px; font-variant-numeric: tabular-nums; }
.quick-info { color: var(--muted); font-size: 12px; }
.quick-id { margin-left: auto; color: var(--muted); font: 11px var(--font-mono); }
.item-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.item-head, .item-row {
  display: grid; grid-template-columns: 190px 140px minmax(180px, 1fr) 130px 52px;
  gap: 8px; align-items: center; width: 100%;
}
.item-head { color: var(--muted); font-size: 11px; font-weight: 600; padding: 0 2px; }
.item-name { display: flex; align-items: center; gap: 8px; font-size: 13px; font-weight: 600; min-width: 0; }
@media (max-width: 900px) {
  .item-head { display: none; }
  .item-row { grid-template-columns: 1fr; }
}
</style>
