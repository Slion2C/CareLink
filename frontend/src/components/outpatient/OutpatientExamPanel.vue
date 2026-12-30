<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { examAdviceStatusLabel, fmtDateTime, labelOf } from '@/utils/labels'
import './OutpatientExamPanel.styles.scss'
import { useOutpatientExamPanel } from './useOutpatientExamPanel'
import type { OutpatientExamPanelProps } from './outpatientExamPanelContext'

const props = defineProps<OutpatientExamPanelProps>()
const {
  canAccessOutpatientStation,
  loadOrderId,
  cancelReason,
  currentOrder,
  activeOrderId,
  resultDialogOpen,
  activeExamItem,
  openResultDetail,
  createForm,
  catalogType,
  catalogKeyword,
  submitBlockMessage,
  payerState,
  onPayerInput,
  resetDraftForm,
  catalogById,
  filteredCatalogItems,
  hasUnavailableDetails,
  isCatalogSelected,
  toggleCatalogItem,
  onCatalogItemChange,
  removeUnavailableItems,
  removeItem,
  createOrder,
  doLoadOrder,
  submitPayment,
  syncPayment,
  canSyncPayment,
  cancelOrder,
} = useOutpatientExamPanel(props)

const detailCardRef = ref<HTMLElement | null>(null)
const detailHighlighted = ref(false)
let highlightTimer: ReturnType<typeof setTimeout> | null = null

function flashDetailCard() {
  if (highlightTimer) clearTimeout(highlightTimer)
  detailHighlighted.value = true
  highlightTimer = setTimeout(() => {
    detailHighlighted.value = false
    highlightTimer = null
  }, 1600)
}

async function viewHistoryOrder(examOrderId: string) {
  const loaded = await doLoadOrder(examOrderId, true)
  if (!loaded) return
  await nextTick()
  detailCardRef.value?.scrollIntoView({ behavior: 'smooth', block: 'center' })
  flashDetailCard()
}

onBeforeUnmount(() => {
  if (highlightTimer) clearTimeout(highlightTimer)
  highlightTimer = null
})

// 选中患者/挂号变化（含刷新、重登后带挂号进入）时从后端恢复本挂号检查单列表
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
  resetDraftForm()
  loadOrderId.value = ''
  cancelReason.value = ''
  void refreshCatalog()
  void restoreOrders()
}, { flush: 'sync' })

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
  if (reason === 'UNAVAILABLE') {
    return '不可开 · 暂不可用'
  }
  return reason ? `不可开 · ${labelOf(reason)}` : '不可开 · 暂不可用'
}

async function refreshCatalog() {
  const size = props.station.catalogItems.value.length > 50 ? 100 : 50
  await props.station.loadCatalog({ enabled: true, page: 1, size })
}

onMounted(() => {
  void props.station.loadCatalog({ enabled: true, page: 1, size: 50 })
  void restoreOrders()
})
</script>

<template>
  <div class="outpatient-panel outpatient-exam-panel calm-panel">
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
      <el-button :loading="station.loading.value" @click="doLoadOrder(undefined, true)">加载检查单</el-button>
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
          <div
            v-if="station.catalogTotal.value > station.catalogItems.value.length"
            class="catalog-toolbar"
          >
            <span class="muted">
              当前显示 {{ station.catalogItems.value.length }} / 共 {{ station.catalogTotal.value }} 项
            </span>
            <el-button
              size="small"
              :loading="station.catalogLoading.value"
              @click="station.loadCatalog({ enabled: true, page: 1, size: 100 })"
            >
              加载更多（100 项）
            </el-button>
          </div>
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
            <div v-for="(row, index) in createForm.items" :key="index" class="item-row">
              <el-select
                v-model="row.medicalTechnologyId"
                filterable
                placeholder="选择检查/检验项目"
                style="width: 220px"
                @change="onCatalogItemChange(row)"
              >
                <el-option
                  v-for="catalog in station.catalogItems.value"
                  :key="catalog.medicalTechnologyId"
                  :label="`${catalog.techName} · ¥${catalog.techPrice}`"
                  :value="catalog.medicalTechnologyId"
                  :disabled="!catalog.orderable"
                />
              </el-select>
              <el-select
                v-model="row.examType"
                style="width: 130px"
                :disabled="Boolean(row.medicalTechnologyId && catalogById.has(row.medicalTechnologyId))"
              >
                <el-option label="检查" value="CHECK" />
                <el-option label="检验" value="INSPECTION" />
              </el-select>
              <el-input v-model="row.requestInfo" placeholder="检查目的" style="flex: 1; min-width: 180px" />
              <el-input-number v-model="row.quantity" :min="0.001" :step="1" style="width: 120px" />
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
        <el-form-item label="付款账号">
          <el-input :model-value="payerState.payerUserId" placeholder="按患者自动填入，查不到时手填患者登录账号" style="width: 260px" @input="onPayerInput" />
        </el-form-item>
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
          {{ currentOrder.payStatus === 'PAID' ? '已缴费' : (!currentOrder.payOrderNo && currentOrder.cancelState === 'NONE' ? '未提交缴费' : '待患者缴费') }}
        </el-tag>
        <span v-else class="muted">确认开单后系统自动生成待缴费单</span>
        <el-button
          v-if="currentOrder && !currentOrder.payOrderNo && currentOrder.cancelState === 'NONE'"
          type="primary"
          :loading="station.submitting.value"
          :disabled="!canAccessOutpatientStation || station.submitting.value"
          @click="submitPayment"
        >
          提交缴费单
        </el-button>
        <el-button
          type="primary"
          :loading="station.submitting.value"
          :disabled="!canSyncPayment"
          @click="syncPayment"
        >
          核验缴费
        </el-button>
        <span v-if="currentOrder && currentOrder.payStatus !== 'PAID'" class="muted">
          患者缴费后点击「核验缴费」同步实付状态；签到由医技科完成，本页支持查看签到状态与执行结果
        </span>
        <span v-else-if="currentOrder?.payStatus === 'PAID'" class="muted">已缴费，患者前往医技科签到后可在此查看签到状态与检查结果</span>
        <el-button :disabled="!activeOrderId" :loading="station.loading.value" @click="doLoadOrder(undefined, true)">刷新状态</el-button>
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

    <div v-if="currentOrder" ref="detailCardRef" class="exam-detail-anchor" :class="{ 'exam-detail-anchor--highlight': detailHighlighted }">
      <el-card shadow="never" header="检查申请详情">
      <el-descriptions :column="3" border size="small">
        <el-descriptions-item label="申请号">{{ currentOrder.examOrderNo }}</el-descriptions-item>
        <el-descriptions-item label="患者编号">{{ currentOrder.patientId }}</el-descriptions-item>
        <el-descriptions-item label="总金额">{{ currentOrder.totalAmount }}</el-descriptions-item>
        <el-descriptions-item label="缴费单号">{{ currentOrder.payOrderNo ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="支付状态">{{ currentOrder.payStatus ? labelOf(currentOrder.payStatus) : '未提交缴费' }}</el-descriptions-item>
        <el-descriptions-item label="撤销状态">{{ labelOf(currentOrder.cancelState) }}</el-descriptions-item>
        <el-descriptions-item label="全部完成">{{ currentOrder.allDone ? '是' : '否' }}</el-descriptions-item>
        <el-descriptions-item label="AI 建议">{{ examAdviceStatusLabel(currentOrder.adviceStatus) }}</el-descriptions-item>
        <el-descriptions-item label="申请时间">{{ fmtDateTime(currentOrder.createdAt) }}</el-descriptions-item>
      </el-descriptions>
      <div v-if="currentOrder.diagnosisAdvice" class="exam-advice-box">
        <div class="exam-advice-box__head">
          <strong class="exam-advice-box__title">AI 诊断建议（仅供参考，须经接诊医生核验）</strong>
          <el-tag v-if="currentOrder.adviceAllergyStatus" size="small" effect="plain" :type="currentOrder.adviceAllergyStatus === 'HAS_ALLERGY' ? 'danger' : currentOrder.adviceAllergyStatus === 'UNKNOWN' ? 'warning' : 'success'">
            过敏参考：{{ labelOf(currentOrder.adviceAllergyStatus) }}
          </el-tag>
        </div>
        <div class="exam-advice-box__body">{{ currentOrder.diagnosisAdvice }}</div>
        <div v-if="currentOrder.adviceEvidence" class="exam-advice-box__evidence">依据参考：{{ currentOrder.adviceEvidence }}</div>
      </div>
      <el-table :data="currentOrder.items" border size="small" class="exam-items-table">
        <el-table-column label="检查检验项目" min-width="150">
          <template #default="{ row }">
            <div class="exam-item-cell">
              <span class="exam-item-cell__name">{{ row.itemName }}</span>
              <el-tag size="small" effect="plain" :type="row.examType === 'CHECK' ? 'warning' : 'success'">
                {{ labelOf(row.examType) }}
              </el-tag>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="签到与进度" width="168">
          <template #default="{ row }">
            <div class="exam-status-tags">
              <el-tag size="small" :type="row.checkInStatus === 'CHECKED_IN' ? 'success' : 'info'">
                {{ labelOf(row.checkInStatus) }}
              </el-tag>
              <el-tag size="small" effect="plain" :type="row.examState === 'DONE' ? 'success' : 'warning'">
                {{ labelOf(row.examState) }}
              </el-tag>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="结果摘要" min-width="240">
          <template #default="{ row }">
            <span
              class="exam-result-snippet"
              :class="{ 'exam-result-snippet--empty': !row.examResult }"
              :title="row.examResult ? labelOf(row.examResult) : '待医技科回写'"
            >
              {{ row.examResult ? labelOf(row.examResult) : '待医技科回写' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="报告" width="88" align="center">
          <template #default="{ row }">
            <el-tag size="small" effect="plain" :type="row.resultFileId ? 'success' : 'info'">
              {{ row.resultFileId ? '已出具' : '未出具' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="104" align="center">
          <template #default="{ row }">
            <el-button size="small" plain type="primary" @click="openResultDetail(row)">
              查看结果
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      </el-card>
    </div>

    <el-dialog
      v-model="resultDialogOpen"
      title="检查检验分项状态与结果"
      width="560px"
      append-to-body
    >
      <el-descriptions v-if="activeExamItem" :column="2" border size="small">
        <el-descriptions-item label="项目名称">{{ activeExamItem.itemName }}</el-descriptions-item>
        <el-descriptions-item label="项目类型">{{ labelOf(activeExamItem.examType) }}</el-descriptions-item>
        <el-descriptions-item label="签到状态">
          <el-tag size="small" :type="activeExamItem.checkInStatus === 'CHECKED_IN' ? 'success' : 'info'">
            {{ labelOf(activeExamItem.checkInStatus) }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="业务状态">{{ labelOf(activeExamItem.examState) }}</el-descriptions-item>
        <el-descriptions-item label="分诊设备">{{ activeExamItem.equipmentId ? `设备 ${activeExamItem.equipmentId}` : '待分配' }}</el-descriptions-item>
        <el-descriptions-item label="分诊说明">{{ activeExamItem.assignReason || '—' }}</el-descriptions-item>
        <el-descriptions-item label="检查报告">{{ activeExamItem.resultFileId ? '已出具（受控文件）' : '未出具' }}</el-descriptions-item>
        <el-descriptions-item label="完成时间">{{ fmtDateTime(activeExamItem.finishTime) }}</el-descriptions-item>
        <el-descriptions-item label="分项编号" :span="2">{{ activeExamItem.examRequestId }}</el-descriptions-item>
        <el-descriptions-item label="执行结果" :span="2">
          <div class="exam-result-full">
            {{ activeExamItem.examResult ? labelOf(activeExamItem.examResult) : '医技科尚未回写执行结果，请在检查完成后点击「刷新状态」查看。' }}
          </div>
        </el-descriptions-item>
      </el-descriptions>
      <template #footer>
        <el-button size="small" :loading="station.loading.value" @click="doLoadOrder(undefined, true)">刷新状态</el-button>
        <el-button size="small" type="primary" @click="resultDialogOpen = false">关闭</el-button>
      </template>
    </el-dialog>

    <el-card shadow="never" header="本挂号检查单">
      <p v-if="station.ordersHistory.value.length === 0" class="muted">
        {{ registrationId.trim() ? '本挂号暂无检查单，确认开单后在此恢复展示' : '请先选择患者/挂号' }}
      </p>
      <el-table v-else :data="station.ordersHistory.value" border size="small">
        <el-table-column label="申请号">
          <template #default="{ row }">
            <span>{{ row.examOrderNo }}</span>
            <el-tag
              v-if="currentOrder?.examOrderId === row.examOrderId"
              size="small"
              type="success"
              style="margin-left: 8px"
            >
              当前查看
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="申请时间" width="160"><template #default="{ row }">{{ fmtDateTime(row.createdAt) }}</template></el-table-column>
        <el-table-column label="支付状态" width="130"><template #default="{ row }">{{ row.payStatus ? labelOf(row.payStatus) : '未提交缴费' }}</template></el-table-column>
        <el-table-column label="撤销状态" width="110"><template #default="{ row }">{{ labelOf(row.cancelState) }}</template></el-table-column>
        <el-table-column label="操作" width="110">
          <template #default="{ row }">
            <el-button
              size="small"
              :type="currentOrder?.examOrderId === row.examOrderId ? 'primary' : 'default'"
              plain
              :loading="station.loading.value && loadOrderId === row.examOrderId"
              @click="viewHistoryOrder(row.examOrderId)"
            >
              查看
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>
  </div>
</template>
