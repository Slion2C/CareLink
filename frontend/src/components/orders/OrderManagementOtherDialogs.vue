<script setup lang="ts">
import type { OrderManagementCtx } from '@/components/orders/orderManagementContext'

const props = defineProps<{ ctx: OrderManagementCtx }>()
const {
  planOpen,
  planDrawerHint,
  planDrawerEmptyText,
  activeOrder,
  orderContent,
  STATUS_LABELS,
  canGoNursing,
  goNursingWorkbench,
  orders,
  fmtDateTime,
  frequencyLabel,
  labelOf,
  skinTestOpen,
  skinTestTarget,
  skinTestResult,
  confirmSkinTest,
  stopOpen,
  reason,
  confirmStop,
  cancelOpen,
  confirmCancel,
  rejectOpen,
  confirmReject,
} = props.ctx
</script>

<template>
    <el-drawer v-model="planOpen" class="order-modal" title="执行计划" size="520px">
      <p v-if="activeOrder" class="muted" style="margin:0 0 12px">
        {{ orderContent(activeOrder) }}
        <el-tag
          size="small"
          :type="activeOrder.status === 'ACTIVE' ? 'success' : activeOrder.status === 'PENDING_VERIFY' ? 'warning' : activeOrder.status === 'RETURNED' ? 'danger' : 'info'"
        >{{ STATUS_LABELS[activeOrder.status] || labelOf(activeOrder.status) }}</el-tag>
      </p>
      <el-alert :title="planDrawerHint" type="info" :closable="false" show-icon style="margin-bottom:12px" />
      <div
        v-if="canGoNursing"
        class="plan-drawer-actions"
        style="display:flex;align-items:center;justify-content:space-between;gap:8px;margin-bottom:12px"
      >
        <span class="muted">护士/护士长可前往护理执行页完成执行登记或派工。</span>
        <el-button type="primary" size="small" @click="goNursingWorkbench">前往护理执行</el-button>
      </div>
      <el-table
        :data="orders.detail.value?.executionPlans ?? []"
        :empty-text="planDrawerEmptyText"
        row-key="planId"
      >
        <el-table-column prop="planDate" label="日期" width="120" />
        <el-table-column label="计划时间" min-width="160">
          <template #default="{ row }">{{ fmtDateTime(row.plannedTime) }}</template>
        </el-table-column>
        <el-table-column label="周期" width="150">
          <template #default="{ row }">{{ frequencyLabel(row.cycleCode) }}</template>
        </el-table-column>
        <el-table-column label="状态" width="110">
          <template #default="{ row }">{{ labelOf(row.status) }}</template>
        </el-table-column>
        <el-table-column label="护理任务" width="100">
          <template #default="{ row }">{{ row.taskId ? '已生成' : '未生成' }}</template>
        </el-table-column>
      </el-table>
    </el-drawer>

    <el-dialog v-model="skinTestOpen" class="order-modal" title="录入皮试结果" width="420px">
      <p class="muted">{{ skinTestTarget?.itemName }}：皮试阴性才可校对通过与执行；阳性将拦截校对。</p>
      <el-radio-group v-model="skinTestResult">
        <el-radio value="NEGATIVE">阴性</el-radio>
        <el-radio value="POSITIVE">阳性</el-radio>
      </el-radio-group>
      <template #footer>
        <el-button @click="skinTestOpen = false">取消</el-button>
        <el-button type="primary" :loading="orders.saving.value" @click="confirmSkinTest">确认录入</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="stopOpen" class="order-modal" title="停止医嘱" width="420px">
      <el-alert
        title="停嘱后未执行部分的已记账费用将自动退回，可在费用明细中核对。"
        type="info"
        :closable="false"
        show-icon
        style="margin-bottom: 12px"
      />
      <el-input v-model="reason" type="textarea" maxlength="500" placeholder="停嘱原因" />
      <template #footer>
        <el-button @click="stopOpen = false">取消</el-button>
        <el-button type="danger" :loading="orders.saving.value" @click="confirmStop">确认停嘱</el-button>
      </template>
    </el-dialog>
    <el-dialog v-model="cancelOpen" class="order-modal" title="取消医嘱" width="420px">
      <el-input v-model="reason" type="textarea" maxlength="500" placeholder="取消原因" />
      <template #footer>
        <el-button @click="cancelOpen = false">返回</el-button>
        <el-button type="primary" :loading="orders.saving.value" @click="confirmCancel">确认取消</el-button>
      </template>
    </el-dialog>
    <el-dialog v-model="rejectOpen" class="order-modal" title="驳回医嘱" width="420px">
      <el-input v-model="reason" type="textarea" maxlength="500" placeholder="驳回原因必填" />
      <template #footer>
        <el-button @click="rejectOpen = false">返回</el-button>
        <el-button type="warning" :loading="orders.saving.value" @click="confirmReject">确认驳回</el-button>
      </template>
    </el-dialog>
</template>
