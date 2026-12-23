<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppShell from '@/components/AppShell.vue'
import { classifyVerifyFailure, useOrders, type Order, type OrderCreateRequest } from '@/composables/useOrders'
import { useRolePermissions } from '@/composables/useRolePermissions'
import { orderActionVisibility } from '@/composables/useOrders'

const route = useRoute()
const orders = useOrders()
const { canManageOrders, canVerifyOrders } = useRolePermissions()

const createOpen = ref(false)
const planOpen = ref(false)
const stopOpen = ref(false)
const cancelOpen = ref(false)
const rejectOpen = ref(false)
const activeOrder = ref<Order | null>(null)
const reason = ref('')
const form = reactive<OrderCreateRequest>({
  orderType: 'LONG',
  startTime: new Date().toISOString(),
  source: 'MANUAL',
  debtBypassFlag: false,
  isVerbal: false,
  items: [
    {
      itemType: 'DRUG',
      itemCode: '',
      itemName: '',
      quantity: 1,
      unit: '瓶',
      unitPrice: 0,
      frequencyCode: 'BID',
      routeCode: 'IVGTT',
      durationDays: 1,
      highRisk: false,
      skinTestRequired: false,
    },
  ],
})

const selectedEncounter = computed(
  () => orders.encounters.value.find((item) => item.encounterId === orders.selectedEncounterId.value) ?? null,
)

function hasItemFlag(order: Order, flag: 'highRisk' | 'skinTestRequired') {
  return (order.items ?? []).some((item) => Boolean(item[flag]))
}

function actions(order: Order) {
  return orderActionVisibility(
    {
      showClinicalNav: false,
      navAdmissions: false, navBeds: false, navOrders: false, navNursing: false,
      navEmr: false, navQc: false, navDischarge: false, navHandover: false,
      showConfig: false,
      canCreateAdmission: false,
      canAcceptAdmission: false,
      canCancelAdmission: false,
      canRecommendBed: false,
      canManageBed: false,
      canApproveOverflowBed: false,
      canAdmit: false,
      canTransferOrReissue: false,
      canRecommendDoctor: false,
      canAssignDoctor: false,
      canAcceptDoctor: false,
      canManageOrders: canManageOrders.value,
      canVerifyOrders: canVerifyOrders.value,
      canAssignNursingTasks: false,
      canExecuteNursingTasks: false,
      canManageConsultations: false,
      canEditEmr: false,
      canSignInpatientEmr: false,
      canSignOutpatientEmr: false,
      canArchiveInpatientEmr: false,
      canArchiveOutpatientEmr: false,
      canUseAiAssistant: false,
      canQcReturnEmr: false,
      canInitiateDischarge: false,
      canManageCharges: false,
      canCompleteDischarge: false,
      canCancelDischarge: false,
      canAckCriticalValue: false,
      canAccessOutpatientStation: false,
      canCheckInOutpatientOrder: false,
      canReviewAllergy: false,
      canViewAllergy: false,
    },
    order.status,
  )
}

onMounted(async () => {
  try {
    await orders.loadEncounters()
    const preset = typeof route.query.encounterId === 'string' ? route.query.encounterId : ''
    orders.selectedEncounterId.value = preset || orders.encounters.value[0]?.encounterId || ''
    if (orders.selectedEncounterId.value) {
      await orders.loadOrders()
    }
  } catch {
    ElMessage.error(orders.errorMessage.value || '医嘱页加载失败')
  }
})

async function changeEncounter(encounterId: string) {
  orders.selectedEncounterId.value = encounterId
  try {
    await orders.loadOrders()
  } catch {
    ElMessage.error(orders.errorMessage.value || '医嘱列表加载失败')
  }
}

async function applyFilter() {
  try {
    await orders.loadOrders()
  } catch {
    ElMessage.error(orders.errorMessage.value || '筛选失败')
  }
}

async function showPlans(order: Order) {
  try {
    activeOrder.value = await orders.openOrder(order.orderId)
    planOpen.value = true
  } catch {
    ElMessage.error(orders.errorMessage.value || '执行计划加载失败')
  }
}

async function preview() {
  try {
    await orders.previewOrder(form)
    ElMessage.success('已生成拆分预览')
  } catch {
    ElMessage.error(orders.errorMessage.value || '预览失败')
  }
}

async function createFormal() {
  try {
    const created = await orders.createOrder(form)
    await orders.submitOrder(created)
    createOpen.value = false
    orders.previewPlans.value = []
    ElMessage.success('医嘱已开立并提交校对')
  } catch {
    ElMessage.error(orders.errorMessage.value || '开立失败')
  }
}

async function submit(order: Order) {
  try {
    await orders.submitOrder(order)
    ElMessage.success('已提交校对')
  } catch {
    ElMessage.error(orders.errorMessage.value || '提交失败')
  }
}

async function verify(order: Order) {
  try {
    await orders.verifyOrder(order)
    ElMessage.success('校对通过')
  } catch (error) {
    const kind = classifyVerifyFailure(error)
    if (kind === 'dependency') {
      await ElMessageBox.alert(orders.errorMessage.value || '过敏或外部依赖暂不可用', '外部依赖不可用', { type: 'warning' })
      return
    }
    if (kind === 'conflict') {
      await ElMessageBox.alert(orders.errorMessage.value || '校对被拦截', '医嘱校对未通过', { type: 'warning' })
      return
    }
    ElMessage.error(orders.errorMessage.value || '校对失败')
  }
}

function openReason(order: Order, kind: 'stop' | 'cancel' | 'reject') {
  activeOrder.value = order
  reason.value = ''
  stopOpen.value = kind === 'stop'
  cancelOpen.value = kind === 'cancel'
  rejectOpen.value = kind === 'reject'
}

async function confirmStop() {
  if (!activeOrder.value || !reason.value.trim()) {
    ElMessage.warning('请填写停嘱原因')
    return
  }
  try {
    await orders.stopOrder(activeOrder.value, reason.value.trim())
    stopOpen.value = false
    ElMessage.success('已停止医嘱')
  } catch {
    ElMessage.error(orders.errorMessage.value || '停嘱失败')
  }
}

async function confirmCancel() {
  if (!activeOrder.value || !reason.value.trim()) {
    ElMessage.warning('请填写取消原因')
    return
  }
  try {
    await orders.cancelOrder(activeOrder.value, reason.value.trim())
    cancelOpen.value = false
    ElMessage.success('已取消医嘱')
  } catch {
    ElMessage.error(orders.errorMessage.value || '取消失败')
  }
}

async function confirmReject() {
  if (!activeOrder.value || !reason.value.trim()) {
    ElMessage.warning('请填写驳回原因')
    return
  }
  try {
    await orders.rejectOrder(activeOrder.value, reason.value.trim())
    rejectOpen.value = false
    ElMessage.success('已驳回医嘱')
  } catch {
    ElMessage.error(orders.errorMessage.value || '驳回失败')
  }
}
</script>

<template>
  <AppShell title="住院医嘱">
    <div class="orders">
      <section class="orders__main">
        <div class="orders__toolbar">
          <el-select
            :model-value="orders.selectedEncounterId.value"
            placeholder="选择在院患者"
            filterable
            style="width: 280px"
            @change="changeEncounter"
          >
            <el-option
              v-for="item in orders.encounters.value"
              :key="item.encounterId"
              :label="`${item.inpatientNo} ${item.admissionDiagnosisName || item.patientId}`"
              :value="item.encounterId"
            />
            <el-option
              v-if="orders.selectedEncounterId.value && !selectedEncounter"
              :label="`指定住院 ${orders.selectedEncounterId.value}`"
              :value="orders.selectedEncounterId.value"
            />
          </el-select>
          <el-select v-model="orders.statusFilter.value" clearable placeholder="状态" style="width: 140px" @change="applyFilter">
            <el-option label="草稿" value="DRAFT" />
            <el-option label="待校对" value="PENDING_VERIFY" />
            <el-option label="执行中" value="ACTIVE" />
            <el-option label="已完成" value="COMPLETED" />
            <el-option label="已停止" value="STOPPED" />
            <el-option label="已驳回" value="RETURNED" />
            <el-option label="已取消" value="CANCELLED" />
          </el-select>
          <el-select v-model="orders.typeFilter.value" clearable placeholder="类型" style="width: 120px" @change="applyFilter">
            <el-option label="长期" value="LONG" />
            <el-option label="临时" value="STAT" />
            <el-option label="备用" value="PRN" />
          </el-select>
          <el-button v-if="canManageOrders" type="primary" @click="createOpen = true">开立医嘱</el-button>
        </div>
        <el-alert v-if="orders.errorMessage.value" :title="orders.errorMessage.value" type="error" show-icon />
        <el-table v-loading="orders.loading.value" :data="orders.orders.value" row-key="orderId">
          <el-table-column prop="orderNo" label="医嘱号" min-width="160" />
          <el-table-column prop="orderType" label="类型" width="90" />
          <el-table-column prop="status" label="状态" width="130" />
          <el-table-column label="标记" min-width="180">
            <template #default="{ row }">
              <el-tag v-if="hasItemFlag(row, 'highRisk')" type="danger" size="small">高危</el-tag>
              <el-tag v-if="hasItemFlag(row, 'skinTestRequired')" type="warning" size="small">皮试</el-tag>
              <el-tag v-if="row.isVerbal" size="small">口头</el-tag>
              <el-tag v-if="row.debtBypassFlag" type="info" size="small">免欠费</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" min-width="280">
            <template #default="{ row }">
              <el-button link @click="showPlans(row)">执行计划</el-button>
              <el-button v-if="actions(row).canSubmit" link :disabled="orders.saving.value" @click="submit(row)">提交</el-button>
              <el-button v-if="actions(row).canVerify" link type="success" :disabled="orders.saving.value" @click="verify(row)">校对通过</el-button>
              <el-button v-if="actions(row).canReject" link type="warning" @click="openReason(row, 'reject')">驳回</el-button>
              <el-button v-if="actions(row).canStop" link type="danger" @click="openReason(row, 'stop')">停嘱</el-button>
              <el-button v-if="actions(row).canCancel" link @click="openReason(row, 'cancel')">取消</el-button>
            </template>
          </el-table-column>
        </el-table>
      </section>
      <aside class="orders__ai">
        <h2>AI 意图解析与医嘱安全预审</h2>
        <p>该槽位待 Wave 4 #10 接入真实 G-04 / G-08 后启用。当前不提供模拟预审结果。</p>
      </aside>
    </div>

    <el-drawer v-model="createOpen" title="开立医嘱" size="480px">
      <el-form label-width="96px">
        <el-form-item label="类型">
          <el-select v-model="form.orderType">
            <el-option label="长期" value="LONG" />
            <el-option label="临时" value="STAT" />
            <el-option label="备用" value="PRN" />
          </el-select>
        </el-form-item>
        <el-form-item label="开始时间">
          <el-input v-model="form.startTime" />
        </el-form-item>
        <el-form-item label="项目名称">
          <el-input v-model="form.items[0].itemName" />
        </el-form-item>
        <el-form-item label="项目编码">
          <el-input v-model="form.items[0].itemCode" />
        </el-form-item>
        <el-form-item label="途径">
          <el-input v-model="form.items[0].routeCode" />
        </el-form-item>
        <el-form-item label="频次">
          <el-input v-model="form.items[0].frequencyCode" />
        </el-form-item>
        <el-form-item label="疗程天数">
          <el-input-number v-model="form.items[0].durationDays" :min="1" :max="30" />
        </el-form-item>
        <el-form-item label="单价">
          <el-input-number v-model="form.items[0].unitPrice" :min="0" :precision="2" />
        </el-form-item>
        <el-form-item label="标记">
          <el-checkbox v-model="form.items[0].highRisk">高危</el-checkbox>
          <el-checkbox v-model="form.items[0].skinTestRequired">皮试</el-checkbox>
          <el-checkbox v-model="form.isVerbal">口头</el-checkbox>
          <el-checkbox v-model="form.debtBypassFlag">免欠费</el-checkbox>
        </el-form-item>
      </el-form>
      <div v-if="orders.previewPlans.value.length" class="preview">
        <p>拆分预览 {{ orders.previewPlans.value.length }} 条</p>
        <ul>
          <li v-for="plan in orders.previewPlans.value" :key="`${plan.planDate}-${plan.sequenceNo}`">
            {{ plan.planDate }} {{ plan.plannedTime }} {{ plan.cycleCode }}
          </li>
        </ul>
      </div>
      <template #footer>
        <el-button :loading="orders.saving.value" @click="preview">拆分预览</el-button>
        <el-button type="primary" :loading="orders.saving.value" @click="createFormal">正式开立并提交</el-button>
      </template>
    </el-drawer>

    <el-drawer v-model="planOpen" title="执行计划" size="520px">
      <el-table :data="orders.detail.value?.executionPlans ?? []" row-key="planId">
        <el-table-column prop="planDate" label="日期" width="120" />
        <el-table-column prop="plannedTime" label="计划时间" min-width="180" />
        <el-table-column prop="cycleCode" label="周期" width="90" />
        <el-table-column prop="status" label="状态" width="130" />
        <el-table-column prop="taskId" label="任务" min-width="140" />
      </el-table>
    </el-drawer>

    <el-dialog v-model="stopOpen" title="停止医嘱" width="420px">
      <el-input v-model="reason" type="textarea" maxlength="500" placeholder="停嘱原因" />
      <template #footer>
        <el-button @click="stopOpen = false">取消</el-button>
        <el-button type="danger" :loading="orders.saving.value" @click="confirmStop">确认停嘱</el-button>
      </template>
    </el-dialog>
    <el-dialog v-model="cancelOpen" title="取消医嘱" width="420px">
      <el-input v-model="reason" type="textarea" maxlength="500" placeholder="取消原因" />
      <template #footer>
        <el-button @click="cancelOpen = false">返回</el-button>
        <el-button type="primary" :loading="orders.saving.value" @click="confirmCancel">确认取消</el-button>
      </template>
    </el-dialog>
    <el-dialog v-model="rejectOpen" title="驳回医嘱" width="420px">
      <el-input v-model="reason" type="textarea" maxlength="500" placeholder="驳回原因必填" />
      <template #footer>
        <el-button @click="rejectOpen = false">返回</el-button>
        <el-button type="warning" :loading="orders.saving.value" @click="confirmReject">确认驳回</el-button>
      </template>
    </el-dialog>
  </AppShell>
</template>

<style scoped>
.orders {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 280px;
  gap: 16px;
}

.orders__toolbar {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 12px;
}

.orders__ai {
  padding: 16px;
  border: 1px dashed var(--border);
  background: var(--surface);
}

.orders__ai h2 {
  margin: 0 0 8px;
  font-size: 16px;
}

.preview {
  margin-top: 12px;
  font-size: 13px;
}

@media (max-width: 960px) {
  .orders {
    grid-template-columns: 1fr;
  }
}
</style>
