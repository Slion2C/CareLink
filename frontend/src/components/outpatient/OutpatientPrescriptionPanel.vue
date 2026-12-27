<script setup lang="ts">
import { fmtDateTime, labelOf } from '@/utils/labels'
import './OutpatientPrescriptionPanel.styles.scss'
import {
  useOutpatientPrescriptionPanel,
  type OutpatientPrescriptionPanelEmits,
  type OutpatientPrescriptionPanelProps,
} from './useOutpatientPrescriptionPanel'

const props = defineProps<OutpatientPrescriptionPanelProps>()
const emit = defineEmits<OutpatientPrescriptionPanelEmits>()
const {
  canAccessOutpatientStation,
  canCheckInOutpatientOrder,
  detailId,
  cancelReason,
  reopenHint,
  statusLabel,
  statusTone,
  shortagesText,
  createForm,
  DRUG_OPTIONS,
  drugKeyword,
  drugCatalog,
  drugCatalogLoading,
  drugCatalogError,
  drugSelectOptions,
  searchDrugCatalog,
  isDrugSelected,
  addCatalogDrug,
  onDrugChange,
  removeDrug,
  loadByRegistration,
  loadDetail,
  createPrescription,
  cancelPrescription,
  archiveEmr,
  checkInPrescription,
  prepareReopen,
  interactionUnchecked,
  interactionWarnings,
  archiveResult,
  checkInResult,
} = useOutpatientPrescriptionPanel(props, emit)
</script>

<template>
  <div class="outpatient-panel outpatient-prescription-panel calm-panel">
    <el-alert
      v-if="station.errorMessage.value"
      type="error"
      :closable="false"
      show-icon
      :title="station.errorMessage.value"
    />

    <div class="panel-toolbar">
      <span class="context-chip">挂号单：{{ registrationId || '未设置' }} · 患者：{{ patientId || '未设置' }}</span>
      <el-button type="primary" :loading="station.loading.value" @click="loadByRegistration">
        按挂号加载处方
      </el-button>
      <el-select
        v-model="detailId"
        filterable
        allow-create
        default-first-option
        placeholder="选择本挂号处方"
        style="width: 240px"
      >
        <el-option
          v-for="row in station.prescriptions.value"
          :key="row.prescriptionId"
          :label="`${row.prescriptionNo} · ${statusLabel(row.pharmacyStatus)}`"
          :value="row.prescriptionId"
        />
      </el-select>
      <el-button @click="loadDetail(detailId)">查看处方详情</el-button>
    </div>

    <el-alert
      v-if="interactionUnchecked || interactionWarnings.length > 0"
      type="warning"
      :closable="false"
      show-icon
      :title="interactionUnchecked ? '相互作用知识库未完全覆盖，须药师人工复核' : '存在相互作用提示'"
    >
      <ul class="warning-list">
        <li v-for="(warning, index) in interactionWarnings" :key="index">
          【{{ labelOf(warning.severity) }}】{{ warning.message }}
        </li>
        <li v-if="interactionWarnings.length === 0">未返回明确相互作用明细，禁止视为安全。</li>
      </ul>
    </el-alert>

    <el-card shadow="never" header="开具处方">
      <el-form label-width="110px">
        <el-form-item label="诊断">
          <el-input v-model="createForm.diagnosis" placeholder="如：急性支气管炎" />
        </el-form-item>
        <el-form-item label="关联检查单">
          <el-select
            v-model="createForm.examOrderId"
            filterable
            allow-create
            default-first-option
            clearable
            placeholder="可选：选择本挂号已开检查单"
            style="width: 340px"
          >
            <el-option
              v-for="order in examOrders ?? []"
              :key="order.examOrderId"
              :label="`${order.examOrderNo} · ${order.allDone ? '已完成' : (order.payStatus ? labelOf(order.payStatus) : '待缴费')}`"
              :value="order.examOrderId"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="原处方号">
          <el-select
            v-model="createForm.previousPrescriptionNo"
            filterable
            allow-create
            default-first-option
            clearable
            placeholder="驳回/缺药重开时选择原处方"
            style="width: 340px"
          >
            <el-option
              v-for="row in station.prescriptions.value"
              :key="row.prescriptionId"
              :label="`${row.prescriptionNo} · ${statusLabel(row.pharmacyStatus)}`"
              :value="row.prescriptionNo"
            />
          </el-select>
          <span v-if="reopenHint" class="muted" style="margin-left: 8px">{{ reopenHint }}</span>
        </el-form-item>
        <el-form-item label="药品目录">
          <div class="drug-search-bar">
            <el-input
              v-model="drugKeyword"
              clearable
              placeholder="搜索药品名称 / 编号 / 药理类别（实时查询药房目录）"
              style="width: 340px"
              @keyup.enter="searchDrugCatalog(drugKeyword)"
            />
            <el-button size="small" :loading="drugCatalogLoading" @click="searchDrugCatalog(drugKeyword)">
              搜索药品
            </el-button>
            <el-button size="small" :loading="drugCatalogLoading" @click="drugKeyword = ''; searchDrugCatalog('')">
              刷新全部
            </el-button>
          </div>
          <p v-if="drugCatalogError" class="drug-catalog-error">{{ drugCatalogError }}</p>
          <div class="drug-catalog-list" role="listbox" aria-label="药房药品目录">
            <button
              v-for="drug in drugCatalog"
              :key="drug.drugId"
              type="button"
              class="drug-catalog-row"
              :class="{ selected: isDrugSelected(drug.drugId) }"
              :aria-selected="isDrugSelected(drug.drugId)"
              @click="addCatalogDrug(drug)"
            >
              <span class="drug-catalog-check">{{ isDrugSelected(drug.drugId) ? '✓' : '' }}</span>
              <span class="drug-catalog-name">{{ drug.drugName }}</span>
              <span v-if="drug.drugFormat" class="drug-catalog-spec">{{ drug.drugFormat }}</span>
              <span class="drug-catalog-price">¥{{ drug.drugPrice }}</span>
              <span
                class="drug-catalog-stock"
                :class="{ 'drug-catalog-stock--low': drug.stockQuantity !== null && drug.stockQuantity <= 5 }"
              >
                {{ drug.stockQuantity !== null ? `库存 ${drug.stockQuantity}` : '库存待核验' }}
              </span>
            </button>
            <p v-if="!drugCatalogLoading && drugCatalog.length === 0" class="muted">
              未搜索到匹配药品，可更换关键词或清空搜索框查看全部
            </p>
          </div>
        </el-form-item>
        <el-form-item label="药品明细">
          <div class="item-list">
            <div v-for="(item, index) in createForm.items" :key="index" class="item-row">
              <el-select
                v-model="item.drugId"
                filterable
                placeholder="输入药名筛选或上方搜索添加"
                style="width: 240px"
                @change="onDrugChange(item)"
              >
                <el-option
                  v-for="drug in drugSelectOptions.length ? drugSelectOptions : DRUG_OPTIONS"
                  :key="drug.value"
                  :label="drug.label"
                  :value="drug.value"
                />
              </el-select>
              <el-input v-model="item.drugUsage" placeholder="用法用量" style="flex: 1; min-width: 200px" />
              <el-input-number v-model="item.drugNumber" :min="0.001" :step="1" style="width: 120px" />
              <el-button link type="danger" @click="removeDrug(index)">移除</el-button>
            </div>
            <el-button link type="primary" @click="createForm.items.push({ drugId: '', drugUsage: '', drugNumber: 1 })">
              添加药品
            </el-button>
          </div>
        </el-form-item>
        <el-form-item>
          <el-button
            type="primary"
            :loading="station.submitting.value"
            :disabled="!canAccessOutpatientStation || station.submitting.value"
            @click="createPrescription"
          >
            开方并执行安全校验
          </el-button>
        </el-form-item>
      </el-form>
    </el-card>

    <el-card shadow="never" header="本挂号处方列表">
      <el-table :data="station.prescriptions.value" border stripe size="small">
        <el-table-column prop="prescriptionNo" label="处方号" width="180" />
        <el-table-column label="药房状态" width="140">
          <template #default="{ row }">
            <el-tag :type="statusTone(row.pharmacyStatus)">{{ statusLabel(row.pharmacyStatus) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="开立时间" width="160"><template #default="{ row }">{{ fmtDateTime(row.createdAt) }}</template></el-table-column>
        <el-table-column prop="diagnosis" label="诊断" />
        <el-table-column prop="totalAmount" label="金额" width="90" />
        <el-table-column label="回退信息">
          <template #default="{ row }">
            <div v-if="row.pharmacyStatus === 'REJECTED' || row.pharmacyStatus === 'RETURNED'">
              <el-alert
                type="error"
                :closable="false"
                :title="`退回原因：${row.returnReason ?? '未填写'}`"
              />
              <div class="muted">缺药明细：{{ shortagesText(row.shortages, row.items) }}</div>
            </div>
            <span v-else-if="row.pharmacyStatus === 'LEGACY'" class="muted">历史旧方，仅只读展示</span>
            <span v-else>—</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="360">
          <template #default="{ row }">
            <el-button size="small" @click="loadDetail(row.prescriptionId)">详情</el-button>
            <el-button
              size="small"
              type="danger"
              :disabled="!canAccessOutpatientStation || !station.canOperatePrescription(row.pharmacyStatus) || station.submitting.value"
              @click="cancelPrescription(row)"
            >
              取消
            </el-button>
            <el-button
              size="small"
              type="warning"
              :disabled="!canAccessOutpatientStation || ['CANCELLED', 'LEGACY'].includes(row.pharmacyStatus)"
              @click="archiveEmr(row)"
            >
              归档病历
            </el-button>
            <el-button
              size="small"
              type="success"
              :disabled="!canCheckInOutpatientOrder || !station.canOperatePrescription(row.pharmacyStatus) || station.submitting.value"
              @click="checkInPrescription(row)"
            >
              药房签到
            </el-button>
            <el-button
              v-if="row.pharmacyStatus === 'REJECTED' || row.pharmacyStatus === 'RETURNED'"
              size="small"
              type="primary"
              @click="prepareReopen(row)"
            >
              按原方重开
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      <div class="panel-toolbar" style="margin-top: 8px">
        <el-input v-model="cancelReason" placeholder="取消原因" style="width: 220px" />
      </div>
    </el-card>

    <el-card v-if="station.currentPrescription.value" shadow="never" header="处方详情">
      <el-descriptions :column="3" border size="small">
        <el-descriptions-item label="处方号">{{ station.currentPrescription.value.prescriptionNo }}</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="statusTone(station.currentPrescription.value.pharmacyStatus)">
            {{ statusLabel(station.currentPrescription.value.pharmacyStatus) }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="患者编号">{{ station.currentPrescription.value.patientId }}</el-descriptions-item>
        <el-descriptions-item label="诊断">{{ station.currentPrescription.value.diagnosis ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="金额">{{ station.currentPrescription.value.totalAmount }}</el-descriptions-item>
        <el-descriptions-item label="原处方号">{{ station.currentPrescription.value.previousPrescriptionNo ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="缴费单号">{{ station.currentPrescription.value.payOrderNo ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="支付状态">{{ labelOf(station.currentPrescription.value.payStatus) }}</el-descriptions-item>
        <el-descriptions-item label="退回原因">{{ station.currentPrescription.value.returnReason ?? '—' }}</el-descriptions-item>
      </el-descriptions>
      <el-table :data="station.currentPrescription.value.items" border size="small" style="margin-top: 10px">
        <el-table-column prop="drugId" label="药品编号" width="90" />
        <el-table-column prop="drugName" label="药品名称" />
        <el-table-column prop="drugUsage" label="用法用量" />
        <el-table-column prop="drugNumber" label="数量" width="90" />
        <el-table-column prop="drugPrice" label="单价" width="90" />
        <el-table-column prop="amount" label="小计" width="90" />
      </el-table>
    </el-card>

    <el-card v-if="archiveResult" shadow="never" header="病历归档结果">
      <el-descriptions :column="3" border size="small">
        <el-descriptions-item label="归档号">{{ archiveResult.archiveNo }}</el-descriptions-item>
        <el-descriptions-item label="归档文件">{{ archiveResult.fileId ? '已生成' : '未生成' }}</el-descriptions-item>
        <el-descriptions-item label="状态">{{ labelOf(archiveResult.status) }}</el-descriptions-item>
        <el-descriptions-item label="归档时间">{{ fmtDateTime(archiveResult.archivedAt) }}</el-descriptions-item>
      </el-descriptions>
    </el-card>

    <el-alert
      v-if="checkInResult"
      type="success"
      :closable="false"
      :title="`最近药房签到：${checkInResult.prescriptionNo}（${statusLabel(checkInResult.checkInStatus)} / ${statusLabel(checkInResult.pharmacyStatus)}）`"
    />
  </div>
</template>
