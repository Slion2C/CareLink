<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { fmtDateTime, labelOf } from '@/utils/labels'
import { ElMessage } from 'element-plus'
import type { PrescriptionView } from '@/api/outpatientPrescription'
import type { OutpatientPrescriptionStation } from '@/composables/useOutpatientPrescription'
import { useRolePermissions } from '@/composables/useRolePermissions'
import { DRUG_OPTIONS } from '@/utils/clinicalDictionaries'

const props = defineProps<{
  station: OutpatientPrescriptionStation
  registrationId: string
  patientId: string
}>()

const emit = defineEmits<{
  (e: 'update:examOrderId', value: string): void
}>()

const { canAccessOutpatientStation, canCheckInOutpatientOrder } = useRolePermissions()
const detailId = ref('')
const cancelReason = ref('')
const reopenHint = ref('')

const STATUS_LABEL: Record<string, string> = {
  CONFIRMED: '已确认',
  CHECKED_IN: '药房已签到',
  CALLED: '已叫号',
  REVIEWED: '已审方',
  WAIT_PAY: '待缴费',
  DISPENSED: '已发药',
  REJECTED: '已驳回',
  RETURNED: '缺药退回',
  CANCELLED: '已取消',
  LEGACY: '历史旧方',
}

function statusLabel(status: string | null | undefined): string {
  if (!status) {
    return '—'
  }
  return STATUS_LABEL[status] ?? labelOf(status)
}

function statusTone(status: string | null | undefined): 'success' | 'warning' | 'danger' | 'info' | undefined {
  if (!status) return undefined
  if (status === 'DISPENSED' || status === 'CONFIRMED') return 'success'
  if (status === 'REJECTED' || status === 'RETURNED' || status === 'CANCELLED') return 'danger'
  if (status === 'LEGACY') return 'info'
  return 'warning'
}

function shortagesText(shortages: unknown): string {
  if (shortages == null) {
    return '—'
  }
  try {
    return JSON.stringify(shortages)
  } catch {
    return String(shortages)
  }
}

const createForm = reactive({
  diagnosis: '',
  examOrderId: '',
  previousPrescriptionNo: '',
  items: [
    {
      drugId: '5',
      drugUsage: '每次1粒，每日3次',
      drugNumber: 1,
    },
  ],
})

const QUICK_DRUGS = DRUG_OPTIONS.map((drug) => ({
  id: drug.value,
  name: drug.label,
  usage: drug.usage,
}))

function onDrugChange(item: { drugId: string; drugUsage: string }) {
  const drug = DRUG_OPTIONS.find((option) => option.value === item.drugId)
  if (drug && !item.drugUsage.trim()) item.drugUsage = drug.usage
}

function addQuickDrug(drug: { id: string; name: string; usage: string }) {
  createForm.items.push({
    drugId: drug.id,
    drugUsage: drug.usage,
    drugNumber: 1,
  })
}

function removeDrug(index: number) {
  createForm.items.splice(index, 1)
}

async function loadByRegistration() {
  const regId = props.registrationId.trim()
  if (!regId) {
    ElMessage.warning('请先填写当前挂号单号')
    return
  }
  try {
    await props.station.loadByRegistration(regId)
  } catch {
    ElMessage.error(props.station.errorMessage.value || '处方列表加载失败')
  }
}

async function loadDetail(prescriptionId: string) {
  detailId.value = prescriptionId
  try {
    await props.station.loadDetail(prescriptionId)
  } catch {
    ElMessage.error(props.station.errorMessage.value || '处方详情加载失败')
  }
}

async function createPrescription() {
  if (!canAccessOutpatientStation.value) {
    return
  }
  const regId = props.registrationId.trim()
  if (!regId) {
    ElMessage.warning('请先填写当前挂号单号')
    return
  }
  if (createForm.items.length === 0) {
    ElMessage.warning('请至少添加一个药品明细')
    return
  }
  try {
    const created = await props.station.createPrescription(regId, {
      diagnosis: createForm.diagnosis.trim() || null,
      examOrderId: createForm.examOrderId.trim() || null,
      previousPrescriptionNo: createForm.previousPrescriptionNo.trim() || null,
      items: createForm.items.map((item) => ({
        drugId: item.drugId.trim(),
        drugUsage: item.drugUsage.trim(),
        drugNumber: Number(item.drugNumber),
      })),
    })
    if (props.registrationId.trim() !== regId) {
      return
    }
    detailId.value = created.prescriptionId
    reopenHint.value = ''
    ElMessage.success('处方已创建')
    await loadByRegistration()
  } catch {
    ElMessage.error(props.station.errorMessage.value || '处方创建失败')
  }
}

async function cancelPrescription(row: PrescriptionView) {
  if (!canAccessOutpatientStation.value || !props.station.canOperatePrescription(row.pharmacyStatus)) {
    return
  }
  const contextRegistrationId = props.registrationId
  try {
    await props.station.cancel(row.prescriptionId, {
      version: row.version,
      reason: cancelReason.value.trim() || null,
    })
    if (props.registrationId !== contextRegistrationId) {
      return
    }
    ElMessage.success('处方已取消')
    await loadByRegistration()
  } catch {
    ElMessage.error(props.station.errorMessage.value || '处方取消失败')
  }
}

async function archiveEmr(row: PrescriptionView) {
  if (!canAccessOutpatientStation.value) {
    return
  }
  const contextRegistrationId = props.registrationId
  try {
    const archive = await props.station.archiveEmr(row.prescriptionId)
    if (props.registrationId !== contextRegistrationId) {
      return
    }
    ElMessage.success(`病历已归档：${archive.archiveNo}`)
  } catch {
    ElMessage.error(props.station.errorMessage.value || '病历归档失败')
  }
}

async function checkInPrescription(row: PrescriptionView) {
  if (!canCheckInOutpatientOrder.value || !props.station.canOperatePrescription(row.pharmacyStatus)) {
    return
  }
  const contextRegistrationId = props.registrationId
  try {
    const view = await props.station.checkIn(row.prescriptionNo)
    if (props.registrationId !== contextRegistrationId) {
      return
    }
    ElMessage.success(`药房签到成功：${statusLabel(view.checkInStatus)}`)
    await loadByRegistration()
  } catch {
    ElMessage.error(props.station.errorMessage.value || '药房签到失败')
  }
}

function prepareReopen(row: PrescriptionView) {
  createForm.previousPrescriptionNo = row.prescriptionNo
  createForm.diagnosis = row.diagnosis ?? ''
  createForm.examOrderId = row.examOrderId ?? ''
  reopenHint.value = `已按原方 ${row.prescriptionNo} 预填重开信息`
  ElMessage.info(reopenHint.value)
}

const interactionUnchecked = computed(() => props.station.lastInteractionUnchecked.value)
const interactionWarnings = computed(() => props.station.lastInteractionWarnings.value)
const archiveResult = computed(() => props.station.lastArchive.value)
const checkInResult = computed(() => props.station.lastCheckIn.value)

watch([() => props.registrationId, () => props.patientId], () => {
  props.station.resetContext()
  detailId.value = ''
  cancelReason.value = ''
  reopenHint.value = ''
  createForm.diagnosis = ''
  createForm.examOrderId = ''
  createForm.previousPrescriptionNo = ''
}, { flush: 'sync' })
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
          <el-input v-model="createForm.examOrderId" placeholder="可选：从检查面板复制同挂号申请单号" style="width: 300px" />
        </el-form-item>
        <el-form-item label="原处方号">
          <el-select
            v-model="createForm.previousPrescriptionNo"
            filterable
            allow-create
            default-first-option
            clearable
            placeholder="驳回/缺药重开时选择原处方"
            style="width: 300px"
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
        <el-form-item label="常用药">
          <el-button
            v-for="drug in QUICK_DRUGS"
            :key="drug.id"
            size="small"
            style="margin: 0 6px 6px 0"
            @click="addQuickDrug(drug)"
          >
            {{ drug.name }}
          </el-button>
        </el-form-item>
        <el-form-item label="药品明细">
          <div class="item-list">
            <div v-for="(item, index) in createForm.items" :key="index" class="item-row">
              <el-select
                v-model="item.drugId"
                filterable
                placeholder="选择药品"
                style="width: 220px"
                @change="onDrugChange(item)"
              >
                <el-option v-for="drug in DRUG_OPTIONS" :key="drug.value" :label="drug.label" :value="drug.value" />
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
              <div class="muted">缺药明细：{{ shortagesText(row.shortages) }}</div>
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

<style scoped>
.outpatient-panel { display: flex; flex-direction: column; gap: 16px; }
.panel-toolbar { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.item-list { display: flex; flex-direction: column; gap: 8px; width: 100%; }
.item-row { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
.warning-list { margin: 4px 0 0; padding-left: 18px; }
.context-chip { font-size: 12px; color: var(--muted, #4b5563); font-family: var(--font-mono); }
.muted { color: var(--muted, #6b7280); font-size: 12px; }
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
