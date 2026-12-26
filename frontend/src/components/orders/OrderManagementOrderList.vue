<script setup lang="ts">
import type { OrderManagementCtx } from '@/components/orders/orderManagementContext'

const props = defineProps<{ ctx: OrderManagementCtx }>()
const {
  orders,
  canDoctorServiceRecommendation,
  serviceRecommendOpen,
  selectedEncounter,
  displayName,
  orderSummary,
  groupedOrders,
  orderContent,
  hasItemFlag,
  nameWithId,
  fmtDateTime,
  skinTestItems,
  skinTestLabel,
  actions,
  STATUS_LABELS,
  labelOf,
  applyFilter,
  showPlans,
  submit,
  verify,
  openReason,
  openSkinTest,
} = props.ctx
</script>

<template>
        <div class="orders__toolbar">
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
          <el-button
            v-if="canDoctorServiceRecommendation"
            type="primary"
            plain
            :disabled="!orders.selectedEncounterId.value"
            @click="serviceRecommendOpen = true"
          >按病情服务推荐</el-button>
        </div>
        <el-alert v-if="orders.errorMessage.value" :title="orders.errorMessage.value" type="error" show-icon />
        <el-alert
          v-if="orders.ordersTruncated.value"
          :title="`医嘱共 ${orders.ordersTotal.value} 条，当前仅加载前 ${orders.orders.value.length} 条（待校对等未处理医嘱已优先加载），可用状态/类型筛选查看其余医嘱`"
          type="warning"
          show-icon
        />
        <div v-if="selectedEncounter" class="patient-banner">
          <strong>{{ selectedEncounter.inpatientNo }}</strong>
          <span>{{ displayName(selectedEncounter.patientName) }} · 患者编号 {{ selectedEncounter.patientId }}</span>
          <span>{{ selectedEncounter.admissionDiagnosisName || '未填写诊断' }}</span>
          <el-tag type="success" size="small">执行中 {{ orderSummary.active }}</el-tag>
          <el-tag type="warning" size="small">待校对 {{ orderSummary.pending }}</el-tag>
          <el-tag v-if="orderSummary.returned" type="danger" size="small">已驳回 {{ orderSummary.returned }}</el-tag>
        </div>
        <div v-loading="orders.loading.value" class="groups">
          <p v-if="!orders.orders.value.length" class="empty">暂无医嘱，可在患者卡片中点击开立医嘱</p>
          <section v-for="group in groupedOrders" :key="group.type" class="group">
            <h3>{{ group.label }} <small>{{ group.items.length }} 条</small></h3>
            <article
              v-for="row in group.items"
              :key="row.orderId"
              class="order-card"
              :class="`is-${row.status.toLowerCase()}`"
            >
              <div class="order-main">
                <strong>{{ orderContent(row) }}</strong>
                <el-tag v-if="hasItemFlag(row, 'highRisk')" type="danger" size="small">高危</el-tag>
                <el-tag v-if="hasItemFlag(row, 'skinTestRequired')" type="warning" size="small">皮试</el-tag>
                <el-tag v-if="row.isVerbal" size="small">口头</el-tag>
                <div class="muted">
                  {{ row.orderNo }} · 开立医生 {{ row.doctorId ? nameWithId(row.doctorName, row.doctorId) : '—' }} ·
                  开立 {{ row.createdAt ? fmtDateTime(row.createdAt) : '—' }} ·
                  生效 {{ row.startTime ? fmtDateTime(row.startTime) : '—' }}
                  <span v-if="row.verifiedBy"> · 校对 {{ nameWithId(row.verifiedByName, row.verifiedBy) }}</span>
                </div>
                <div v-for="item in skinTestItems(row)" :key="item.itemId" class="muted">
                  {{ item.itemName }} · {{ skinTestLabel(item.skinTestResult) }}
                  <el-button
                    v-if="actions(row).canRecordSkinTest"
                    link
                    type="warning"
                    :disabled="orders.saving.value"
                    @click="openSkinTest(row, item.itemId, item.itemName)"
                  >录入皮试结果</el-button>
                </div>
                <div v-if="row.status === 'RETURNED' && row.rejectReason" class="reject">驳回原因：{{ row.rejectReason }}</div>
                <div v-if="row.status === 'STOPPED' && row.stopReason" class="muted">停嘱原因：{{ row.stopReason }}</div>
              </div>
              <el-tag
                :type="row.status === 'ACTIVE' ? 'success' : row.status === 'PENDING_VERIFY' ? 'warning' : row.status === 'RETURNED' ? 'danger' : 'info'"
              >{{ STATUS_LABELS[row.status] || labelOf(row.status) }}</el-tag>
              <div class="order-actions">
                <el-button link @click="showPlans(row)">执行计划</el-button>
                <el-button v-if="actions(row).canSubmit" link :disabled="orders.saving.value" @click="submit(row)">提交</el-button>
                <el-button v-if="actions(row).canVerify" link type="success" :disabled="orders.saving.value" @click="verify(row)">校对通过</el-button>
                <el-button v-if="actions(row).canReject" link type="warning" @click="openReason(row, 'reject')">驳回</el-button>
                <el-button v-if="actions(row).canStop" link type="danger" @click="openReason(row, 'stop')">停嘱</el-button>
                <el-button v-if="actions(row).canCancel" link @click="openReason(row, 'cancel')">取消</el-button>
              </div>
            </article>
          </section>
        </div>
</template>
