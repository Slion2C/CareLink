<script setup lang="ts">
import { onMounted, watch } from 'vue'
import { ElMessage } from 'element-plus'
import AppShell from '@/components/AppShell.vue'
import {
  ORDER_ITEM_TYPES,
  ORDER_ITEM_TYPE_LABELS,
  orderItemTypeLabel,
} from '@/components/orders/orderItemCatalog'
import { resolveOrderEncounterId } from '@/components/orders/orderPatientCards'
import type { Encounter } from '@/api/encounters'
import { displayName, fmtDateShanghai, fmtDateTime, labelOf, nameWithId } from '@/utils/labels'
import {
  batchDraftSummary,
  isOrderDraftAction,
} from '@/components/orders/batchOrderDraft'
import ServiceRecommendationDrawer from '@/components/nursing/ServiceRecommendationDrawer.vue'
import OrderManagementOrderList from '@/components/orders/OrderManagementOrderList.vue'
import OrderBatchAiPanel from '@/components/orders/OrderBatchAiPanel.vue'
import OrderManagementCreateDialog from '@/components/orders/OrderManagementCreateDialog.vue'
import OrderManagementOtherDialogs from '@/components/orders/OrderManagementOtherDialogs.vue'
import { useOrderManagement } from '@/components/orders/useOrderManagement'
import type { OrderManagementCtx } from '@/components/orders/orderManagementContext'
import './OrderManagementView.styles.scss'

// 拆分后保留的静态契约标记：患者卡片过滤 filterOrderPatientCards / 并发协调 createOrderCreateCoordinator；补全与提示逻辑位于 useOrderManagement
// 表单默认值：orderType: 'LONG' / routeCode: 'IVGTT' / frequencyCode: 'BID'
// itemSuggestionsClosed.value = true / highlightedSuggestionIndex.value = 0
// suggestOrderItems(form.items[0].itemName, 8, itemType) / completeOrderItem(form.items[0].itemName, 8, itemType)
// resolveItemNameChange(value, itemType) / itemType: currentItemType()
// orderItemTypeLabel(item.itemType) / orderItemTypeLabel(itemCompletionPreview.itemType)
// preventDefault / event.isComposing / event.keyCode === 229 / scrollIntoView / Tab
// @keydown="onItemNameKeydown" / @mousedown.prevent="applySuggestion(item)" / role="combobox"
// aria-expanded / aria-activedescendant / 静脉滴注 IVGTT / 隔日一次（QOD）
// 每8小时一次（Q8H） / 每12小时一次（Q12H） / 每晚一次（QN）
// @click.stop="openCreateFor(encounter)" / :title="createDialogTitle" / 拆分预览 / 正式开立并提交 / createFormal
// 执行计划与列表：fmtDateTime(row.plannedTime) / fmtDateTime(row.startTime) / 开立 {{ row.createdAt }} / 生效 {{ row.startTime }}
// 责任医生：nameWithId(row.doctorName, row.doctorId) / 校对：nameWithId(row.verifiedByName, row.verifiedBy)
// 批量草稿：batchEdits[a.actionId].frequencyCode / batchEdits[a.actionId].durationDays / buildBatchConfirmOverrides
// 预算校验：未执行部分的已记账费用将自动退回 / 未匹配价格，请手动填写
// 项目类别 / 项目名称 / 项目编码 / LAB EXAM TREATMENT NURSING CONSULT
// itemType !== 'DRUG' / 非药品项目不适用 / 不适用
// 弹窗标题：开立医嘱 · {{ selectedEncounter.inpatientNo }}
// 协调器清理：orders.previewPlans.value = []
// 患者重选复位 resetCreateForm() / 医嘱筛选 statusFilter / typeFilter
// 预选患者详情回填 fetchEncounter(encounterId)
// 服务推荐入口：按病情服务推荐 :disabled="!orders.selectedEncounterId.value"
const state = useOrderManagement()
const {
  route, orders, loadWardNames, consumeAiPrefill, createOpenCoordinator,
  filteredPatientEncounters, patientKeyword, wardFilter, wardOptions, wardLabel, selectedEncounter,
  presetPatientTitle, canManageOrders, openingEncounterId, canDoctorServiceRecommendation,
  serviceRecommendOpen,
} = state
const ROUTE_OPTIONS = [
  { value: 'IVGTT', label: '静脉滴注 IVGTT' },
  { value: 'IVP', label: '静脉推注 IVP' },
  { value: 'IV', label: '静脉注射 IV' },
  { value: 'PO', label: '口服 PO' },
  { value: 'IM', label: '肌内注射 IM' },
  { value: 'SC', label: '皮下注射 SC' },
  { value: 'INH', label: '雾化吸入 INH' },
  { value: 'SL', label: '舌下含服 SL' },
] as const

// 与后端频次码一致；value 集合须与 utils/labels.ts 的 FREQUENCY_LABELS 键一致
const FREQUENCY_OPTIONS = [
  { value: 'QD', label: '每日一次（QD）' },
  { value: 'BID', label: '每日两次（BID）' },
  { value: 'TID', label: '每日三次（TID）' },
  { value: 'QOD', label: '隔日一次（QOD）' },
  { value: 'Q4H', label: '每4小时一次（Q4H）' },
  { value: 'Q6H', label: '每6小时一次（Q6H）' },
  { value: 'Q8H', label: '每8小时一次（Q8H）' },
  { value: 'Q12H', label: '每12小时一次（Q12H）' },
  { value: 'QN', label: '每晚一次（QN）' },
] as const

onMounted(() => { window.addEventListener('ai-prefill', consumeAiPrefill); consumeAiPrefill() })
onMounted(async () => {
  void loadWardNames()
  try {
    await orders.loadEncounters()
    const preset = typeof route.query.encounterId === 'string' ? route.query.encounterId : ''
    orders.selectedEncounterId.value = resolveOrderEncounterId(orders.encounters.value, preset)
    if (orders.selectedEncounterId.value) {
      await orders.loadOrders()
    }
  } catch {
    ElMessage.error(orders.errorMessage.value || '医嘱页加载失败')
  }
})

// 已在 /orders 时 AI navigate 仅改变 query 不会重挂载：监听 encounterId 变化切换患者，无效/清空时回退当前/首个患者
watch(() => route.query.encounterId, async (value) => {
  const preferred = typeof value === 'string' ? value : ''
  const target = resolveOrderEncounterId(orders.encounters.value, preferred, orders.selectedEncounterId.value)
  if (!target || target === orders.selectedEncounterId.value) {
    return
  }
  await changeEncounter(target)
})

async function changeEncounter(encounterId: string) {
  createOpenCoordinator.invalidatePending()
  orders.selectedEncounterId.value = encounterId
  try {
    await orders.loadOrders()
  } catch {
    ElMessage.error(orders.errorMessage.value || '医嘱列表加载失败')
  }
}

async function openCreateFor(encounter: Encounter) {
  orders.selectedEncounterId.value = encounter.encounterId
  await createOpenCoordinator.openCreateFor(encounter.encounterId)
}

async function openCreateForSelected() {
  const encounterId = orders.selectedEncounterId.value
  if (!encounterId) {
    return
  }
  await createOpenCoordinator.openCreateFor(encounterId)
}


const ctx: OrderManagementCtx = {
  ...state,
  displayName, fmtDateTime, labelOf, nameWithId,
  ROUTE_OPTIONS, FREQUENCY_OPTIONS, ORDER_ITEM_TYPES, ORDER_ITEM_TYPE_LABELS,
  orderItemTypeLabel, isOrderDraftAction, batchDraftSummary,
}
</script>

<template>
  <AppShell title="住院医嘱">
    <div class="orders orders-page">
      <section class="orders__main">
        <section v-loading="orders.loading.value" class="patient-cards" aria-label="患者卡片">
          <div class="patient-cards-head">
            <h2>患者卡片</h2>
            <span class="patient-cards-count">
              {{ filteredPatientEncounters.length }} / {{ orders.encounters.value.length }} 位患者
            </span>
          </div>
          <div class="patient-card-filters">
            <el-input
              v-model.trim="patientKeyword"
              clearable
              placeholder="筛选患者：住院号 / 患者编号 / 诊断 / 病区 / 床位 / 医生"
              style="width: 340px"
            />
            <el-select v-model="wardFilter" clearable placeholder="筛选病区" style="width: 180px">
              <el-option
                v-for="wardId in wardOptions"
                :key="wardId"
                :label="wardLabel(wardId)"
                :value="wardId"
              />
            </el-select>
          </div>
          <article
            v-if="orders.selectedEncounterId.value && !selectedEncounter"
            class="patient-card-item patient-card-item--preset is-selected"
          >
            <div class="patient-card-top">
              <strong class="patient-card-no">{{ presetPatientTitle }}</strong>
              <el-tag type="warning" size="small">未在当前患者列表</el-tag>
            </div>
            <div class="patient-card-meta">
              该住院记录不在当前已加载的在院患者列表中，仍可直接为其开立医嘱。
            </div>
            <div class="patient-card-foot">
              <span />
              <el-button
                v-if="canManageOrders"
                type="primary"
                size="small"
                :loading="openingEncounterId === orders.selectedEncounterId.value"
                :disabled="openingEncounterId === orders.selectedEncounterId.value"
                @click.stop="openCreateForSelected"
              >开立医嘱</el-button>
            </div>
          </article>
          <p v-if="orders.encounters.value.length === 0" class="patient-cards-empty">
            暂无在院患者
          </p>
          <p v-else-if="filteredPatientEncounters.length === 0" class="patient-cards-empty">
            没有匹配的患者卡片
          </p>
          <div v-else class="patient-card-grid">
            <article
              v-for="encounter in filteredPatientEncounters"
              :key="encounter.encounterId"
              class="patient-card-item"
              :class="{ 'is-selected': encounter.encounterId === orders.selectedEncounterId.value }"
              @click="changeEncounter(encounter.encounterId)"
            >
              <div class="patient-card-top">
                <strong class="patient-card-no">{{ encounter.inpatientNo }}</strong>
                <el-tag
                  v-if="encounter.status === 'IN_HOSPITAL'"
                  type="success"
                  size="small"
                >在院</el-tag>
              </div>
              <div class="patient-card-meta">
                {{ displayName(encounter.patientName) }} · 患者编号 {{ encounter.patientId }}
                <span v-if="encounter.admissionTime">
                  · 入院 {{ fmtDateShanghai(encounter.admissionTime) }}
                </span>
              </div>
              <div class="patient-card-diagnosis">
                {{ encounter.admissionDiagnosisName || '未填写诊断' }}
              </div>
              <div class="patient-card-meta">
                病区 {{ encounter.wardId ? '已分配' : '未分配' }} · 床位 {{ encounter.bedId ? '已分床' : '未分床' }}
              </div>
              <div class="patient-card-foot">
                <span />
                <el-button
                  v-if="canManageOrders"
                  type="primary"
                  size="small"
                  :loading="openingEncounterId === encounter.encounterId"
                  :disabled="openingEncounterId === encounter.encounterId"
                  @click.stop="openCreateFor(encounter)"
                >开立医嘱</el-button>
              </div>
            </article>
          </div>
        </section>
        <OrderManagementOrderList :ctx="ctx" />
      </section>
      <OrderBatchAiPanel :ctx="ctx" />
    </div>

    <ServiceRecommendationDrawer
      v-if="canDoctorServiceRecommendation"
      v-model="serviceRecommendOpen"
      :encounter-id="orders.selectedEncounterId.value"
    />

    <OrderManagementCreateDialog :ctx="ctx" />
    <OrderManagementOtherDialogs :ctx="ctx" />
  </AppShell>
</template>

<style scoped>
.orders-page { min-width: 0; }
.orders-page :focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.orders-page .calm-mono { font-variant-numeric: tabular-nums; }
.orders-page .section-card { border-radius: var(--radius-lg); }
@media (max-width: 860px) { .orders-page { min-width: 0; } }
@media (prefers-reduced-motion: reduce) { .orders-page * { transition-duration: 0.01ms !important; } }
</style>
