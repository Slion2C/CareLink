<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import AppShell from '@/components/AppShell.vue'
import { displayName, fmtDateShanghai, fmtDateTime, labelOf } from '@/utils/labels'
import {
  useDischarge,
  validatePayerUserId,
  type ChargeItem,
} from '@/composables/useDischarge'
import { useRolePermissions } from '@/composables/useRolePermissions'
import { useAuthStore } from '@/stores/auth'
import {
  filterDischargePatientCards,
  resolveDischargeEncounterId,
} from '@/components/discharge/dischargePatientCards'
import {
  dischargeGateIssues,
  isDischargeReadOnly,
  paymentGateLabel,
  settlementGateLabel,
} from '@/components/discharge/dischargeGate'
import { useWardNames } from '@/composables/useWardNames'
import {
  buildChargeSplitSummary,
  chargeRowCategoryLabel,
  chargeSplitMoneyText,
  chargeSplitStatusLabel,
  isChargeSplitPending,
  splitMoneyText,
} from '@/components/discharge/chargeSplit'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const { canInitiateDischarge, canManageCharges, canCompleteDischarge, canCancelDischarge } = useRolePermissions()

const {
  encounters,
  selectedEncounterId,
  selectedEncounter,
  discharge,
  charges,
  account,
  summarySigned,
  summaryStatus,
  openOrderCount,
  loading,
  saving,
  errorMessage,
  lastErrorCode,
  visibility,
  loadEncounters,
  selectEncounter,
  refreshAccount,
  refreshCurrent,
  initiate,
  submitCharges,
  complete,
  cancel,
  generateCharges,
  voidCharge,
  adjustCharge,
} = useDischarge()

const initiateOpen = ref(false)
const initiateForm = reactive({
  plannedDischargeDate: '', reason: '', dischargeType: 'IMPROVED',
  followUpOwner: '', followUpPhone: '', consentDocRef: '',
})
const DISCHARGE_TYPE_OPTIONS = [
  { value: 'IMPROVED', label: '好转出院' },
  { value: 'WITH_MEDS', label: '带药出院' },
  { value: 'PENDING_LAB', label: '未回结果随访' },
  { value: 'AGAINST_ADVICE', label: '自动离院' },
  { value: 'TRANSFER', label: '转院' },
  { value: 'DEATH', label: '死亡' },
]
function dischargeTypeLabel(type: string | null | undefined) {
  return DISCHARGE_TYPE_OPTIONS.find((o) => o.value === type)?.label ?? labelOf(type)
}
const completeOpen = ref(false)
const completeNote = ref('')
const cancelOpen = ref(false)
const cancelReason = ref('')
const generateOpen = ref(false)
const generateForm = reactive({ fromDate: '', toDate: '', forceRecalculate: false })
const submitOpen = ref(false)
const payerUserId = ref('')
const voidOpen = ref(false)
const voidTarget = ref<ChargeItem | null>(null)
const voidReason = ref('')
const adjustOpen = ref(false)
const adjustTarget = ref<ChargeItem | null>(null)
const adjustForm = reactive({ quantity: '1', unitPrice: '', amount: '', reason: '' })

const payerError = computed(() => {
  if (!payerUserId.value.trim()) {
    return ''
  }
  return validatePayerUserId(payerUserId.value, auth.userId) ?? ''
})
const refundPendingCount = computed(() => charges.value.filter((item) => item.status === 'REFUND_PENDING').length)
// 医保拆分汇总：服务端汇总优先，旧接口缺字段时按费用行推导，缺失按待确认处理
const splitSummary = computed(() => buildChargeSplitSummary(account.value, charges.value))
const pendingSplitAmount = computed(() => splitSummary.value.pendingSplitAmount)
const hasPendingSplit = computed(() => (pendingSplitAmount.value ?? 0) > 0)
const maxDailyAmount = computed(() => Math.max(0, ...splitSummary.value.daily.map((row) => row.amount)))
function dailyBarWidth(amount: number): string {
  if (maxDailyAmount.value <= 0) return '0%'
  return `${Math.min(100, Math.max(0, (amount / maxDailyAmount.value) * 100))}%`
}
const unbilledCount = computed(() => charges.value.filter((item) => item.status === 'UNBILLED').length)
const isReadOnly = computed(() => isDischargeReadOnly(selectedEncounter.value?.status, discharge.value))
const gateInput = computed(() => ({
  encounterStatus: selectedEncounter.value?.status,
  discharge: discharge.value,
  account: account.value,
  charges: charges.value,
  summarySigned: summarySigned.value,
  summaryStatus: summaryStatus.value,
  openOrderCount: openOrderCount.value,
}))
const gateIssues = computed(() => dischargeGateIssues(gateInput.value))
const settlementLabel = computed(() => settlementGateLabel(gateInput.value))
const paymentLabel = computed(() => paymentGateLabel(gateInput.value))
const summaryGateLabel = computed(() => {
  if (summarySigned.value) {
    return '已签字/归档'
  }
  if (summaryStatus.value) {
    return `未签字（${summaryStatus.value === 'PENDING_SIGN' ? '待签名' : '草稿'}）`
  }
  return '尚未创建'
})
const patientKeyword = ref('')
const wardFilter = ref('')
const statusFilter = ref('')
const filteredEncounters = computed(() => filterDischargePatientCards(encounters.value, {
  keyword: patientKeyword.value,
  wardId: wardFilter.value,
  status: statusFilter.value,
}))
const wardOptions = computed(() => {
  const ids = new Set<string>()
  for (const encounter of encounters.value) {
    const wardId = String(encounter.wardId ?? '').trim()
    if (wardId) {
      ids.add(wardId)
    }
  }
  return Array.from(ids).sort((left, right) => left.localeCompare(right))
})

function todayText(): string {
  const now = new Date()
  const year = now.getFullYear()
  const month = String(now.getMonth() + 1).padStart(2, '0')
  const day = String(now.getDate()).padStart(2, '0')
  return `${year}-${month}-${day}`
}

function moneyText(value: number | null | undefined): string {
  if (value == null) {
    return '—'
  }
  return Number(value).toFixed(2)
}

const STATUS_LABEL: Record<string, string> = {
  IN_HOSPITAL: '在院',
  PENDING_DISCHARGE: '待出院',
  PRE_ADMISSION: '预住院',
  DISCHARGED: '已出院',
  PLANNED: '已计划',
  SUMMARY_PENDING: '待出院小结',
  SETTLEMENT_PENDING: '待结算',
  COMPLETED: '已完成',
  CANCELLED: '已取消',
  UNSETTLED: '未结算',
  SETTLING: '结算中',
  SETTLED: '已结清',
  UNBILLED: '未结算',
  SUBMITTED: '已提交',
  REFUND_PENDING: '退款处理中',
  VOID: '已作废',
  PENDING_PAYMENT: '待付款',
  PAID: '已付款',
  REFUNDED: '已退款',
}

function statusLabel(status: string | null | undefined): string {
  if (!status) {
    return '—'
  }
  return STATUS_LABEL[status] ?? labelOf(status)
}

function statusTone(status: string | null | undefined): 'success' | 'warning' | 'danger' | 'info' | undefined {
  if (!status) {
    return undefined
  }
  if (['COMPLETED', 'SETTLED', 'PAID', 'REFUNDED', 'VOID', 'IN_HOSPITAL', 'DISCHARGED'].includes(status)) {
    return 'success'
  }
  if (['SETTLEMENT_PENDING', 'SUMMARY_PENDING', 'SETTLING', 'SUBMITTED', 'PLANNED', 'UNSETTLED', 'UNBILLED', 'PENDING_PAYMENT', 'PENDING_DISCHARGE'].includes(status)) {
    return 'warning'
  }
  if (status === 'REFUND_PENDING' || status === 'CANCELLED') {
    return 'danger'
  }
  return 'info'
}

async function changeEncounter(encounterId: string) {
  if (saving.value) {
    return
  }
  await selectEncounter(encounterId)
}

async function doRefreshAccount() {
  const summary = await refreshAccount()
  if (summary) {
    ElMessage.success('已刷新付款状态')
  }
}

async function doRefreshCurrent() {
  await refreshCurrent()
}

function openInitiate() {
  initiateForm.plannedDischargeDate = todayText()
  initiateForm.reason = ''
  initiateForm.dischargeType = 'IMPROVED'
  initiateForm.followUpOwner = ''
  initiateForm.followUpPhone = ''
  initiateForm.consentDocRef = ''
  initiateOpen.value = true
}

async function submitInitiate() {
  const type = initiateForm.dischargeType
  if (type === 'PENDING_LAB' && (!initiateForm.followUpOwner.trim() || !initiateForm.followUpPhone.trim())) {
    ElMessage.warning('未回结果出院必须填写随访责任人与联系电话')
    return
  }
  if (type === 'AGAINST_ADVICE' && !initiateForm.consentDocRef.trim()) {
    ElMessage.warning('自动离院必须填写告知书签字引用')
    return
  }
  if (['DEATH', 'TRANSFER', 'AGAINST_ADVICE'].includes(type) && !initiateForm.reason.trim()) {
    ElMessage.warning('该出院类型必须填写发起原因')
    return
  }
  const result = await initiate({
    plannedDischargeDate: initiateForm.plannedDischargeDate || null,
    reason: initiateForm.reason,
    dischargeType: type as never,
    followUpOwner: initiateForm.followUpOwner,
    followUpPhone: initiateForm.followUpPhone,
    consentDocRef: initiateForm.consentDocRef,
  })
  if (result) {
    initiateOpen.value = false
    ElMessage.success('已发起出院流程')
  }
}

async function submitComplete() {
  const result = await complete(completeNote.value)
  if (result) {
    completeOpen.value = false
    completeNote.value = ''
    ElMessage.success('已完成出院并释放床位')
  }
}

async function submitCancel() {
  const result = await cancel(cancelReason.value)
  if (result) {
    cancelOpen.value = false
    cancelReason.value = ''
    ElMessage.success('已撤销出院流程')
  }
}

function openGenerate() {
  const day = todayText()
  generateForm.fromDate = day
  generateForm.toDate = day
  generateForm.forceRecalculate = false
  generateOpen.value = true
}

async function submitGenerate() {
  const result = await generateCharges({
    fromDate: generateForm.fromDate,
    toDate: generateForm.toDate,
    forceRecalculate: generateForm.forceRecalculate,
  })
  if (result) {
    generateOpen.value = false
    ElMessage.success(`已生成或重算 ${result.generatedCount} 项费用`)
  }
}

function openSubmit() {
  payerUserId.value = ''
  submitOpen.value = true
}

async function submitSettlement() {
  if (!payerUserId.value.trim()) {
    ElMessage.warning('请填写患者或授权代办付款账号')
    return
  }
  const ids = charges.value
    .filter((item) => item.status === 'UNBILLED')
    .map((item) => item.chargeId)
  const result = await submitCharges(payerUserId.value, ids.length > 0 ? ids : undefined)
  if (result) {
    submitOpen.value = false
    ElMessage.success('已提交结算批次，请前往 公共收银台付款')
  }
}

function openVoid(item: ChargeItem) {
  voidTarget.value = item
  voidReason.value = ''
  voidOpen.value = true
}

async function submitVoid() {
  const target = voidTarget.value
  if (!target) {
    return
  }
  const result = await voidCharge(target.chargeId, voidReason.value, target.version)
  if (result) {
    voidOpen.value = false
    ElMessage.success('费用已作废')
  }
}

function openAdjust(item: ChargeItem) {
  adjustTarget.value = item
  adjustForm.quantity = String(item.quantity)
  adjustForm.unitPrice = String(item.unitPrice)
  adjustForm.amount = String(item.amount)
  adjustForm.reason = ''
  adjustOpen.value = true
}

async function submitAdjust() {
  const target = adjustTarget.value
  if (!target) {
    return
  }
  const result = await adjustCharge(target.chargeId, {
    quantity: adjustForm.quantity,
    unitPrice: adjustForm.unitPrice,
    amount: adjustForm.amount,
    reason: adjustForm.reason,
    version: target.version,
  })
  if (result) {
    adjustOpen.value = false
    ElMessage.success('费用已调整')
  }
}

function goEmr() {
  void router.push({
    path: '/emr',
    query: { category: 'INPATIENT', encounterId: selectedEncounterId.value },
  })
}

function goOrders() {
  void router.push({ path: '/orders', query: { encounterId: selectedEncounterId.value } })
}

onMounted(async () => {
  void loadWardNames()
  try {
    await loadEncounters()
    let preset = typeof route.query.encounterId === 'string' ? route.query.encounterId : ''
    const rawPrefill = sessionStorage.getItem('ai-pending-prefill')
    if (rawPrefill) {
      try {
        const action = JSON.parse(rawPrefill)
        if (action?.payload?.form === 'discharge-select') {
          sessionStorage.removeItem('ai-pending-prefill')
          if (action.payload.encounterId) preset = action.payload.encounterId
        }
      } catch { /* 预填解析失败忽略 */ }
    }
    const target = resolveDischargeEncounterId(encounters.value, preset)
    if (target) {
      selectedEncounterId.value = target
      await selectEncounter(target)
    }
  } catch {
    ElMessage.error(errorMessage.value || '出院结算页加载失败')
  }
})

// 已在 /discharge 时 AI navigate 仅改变 query 不会重挂载：监听 encounterId 变化切换患者，无效/清空时回退当前/首个患者
watch(() => route.query.encounterId, async (value) => {
  const preferred = typeof value === 'string' ? value : ''
  const target = resolveDischargeEncounterId(encounters.value, preferred, selectedEncounterId.value)
  if (!target || target === selectedEncounterId.value) {
    return
  }
  await changeEncounter(target)
})
const { wardLabel, loadWardNames } = useWardNames()
</script>

<template>
  <AppShell title="出院准备与结算">
    <div class="discharge-page">
      <el-alert
        v-if="errorMessage"
        class="discharge-alert"
        type="error"
        show-icon
        :closable="false"
        :title="`当前操作未完成（错误码 ${lastErrorCode ?? '—'}）`"
        :description="errorMessage"
      />
      <el-alert
        v-if="isReadOnly"
        class="discharge-alert"
        type="info"
        show-icon
        :closable="false"
        title="该患者已出院，只读查看结算明细"
        description="结算金额、费用明细与缴费状态可查；费用调整、作废、生成与提交结算等写操作已关闭。"
      />

      <el-card shadow="never" class="discharge-card">
        <template #header>
          <div class="card-head">
            <div class="patient-cards-head">
              <span>患者卡片</span>
              <span class="patient-cards-count">
                {{ filteredEncounters.length }} / {{ encounters.length }} 位患者
              </span>
            </div>
            <el-space>
              <el-button :loading="loading" :disabled="saving" @click="doRefreshCurrent">刷新当前患者</el-button>
              <el-button type="primary" plain :loading="loading" :disabled="!selectedEncounterId" @click="doRefreshAccount">
                刷新付款状态
              </el-button>
            </el-space>
          </div>
        </template>
        <div class="patient-card-filters">
          <el-input
            v-model.trim="patientKeyword"
            clearable
            placeholder="筛选患者：住院号 / 患者编号 / 诊断 / 病区 / 床位"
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
          <el-select v-model="statusFilter" clearable placeholder="筛选状态" style="width: 180px">
            <el-option label="在院" value="IN_HOSPITAL" />
            <el-option label="已出院（只读）" value="DISCHARGED" />
          </el-select>
        </div>
        <p v-if="encounters.length === 0" class="patient-cards-empty">当前无在院患者，也无已出院结算记录</p>
        <p v-else-if="filteredEncounters.length === 0" class="patient-cards-empty">没有匹配的患者卡片</p>
        <div v-else class="patient-card-grid">
          <article
            v-for="encounter in filteredEncounters"
            :key="encounter.encounterId"
            class="patient-card-item"
            :class="{ 'is-selected': encounter.encounterId === selectedEncounterId, 'is-disabled': saving }"
            role="button"
            tabindex="0"
            :aria-pressed="encounter.encounterId === selectedEncounterId"
            :aria-disabled="saving"
            @click="changeEncounter(encounter.encounterId)"
            @keydown.enter.prevent="changeEncounter(encounter.encounterId)"
            @keydown.space.prevent="changeEncounter(encounter.encounterId)"
          >
            <div class="patient-card-top">
              <strong class="patient-card-no">{{ encounter.inpatientNo }}</strong>
              <el-tag :type="statusTone(encounter.status)" size="small">{{ statusLabel(encounter.status) }}</el-tag>
            </div>
            <div class="patient-card-meta">
              {{ displayName(encounter.patientName) }} · 患者编号 {{ encounter.patientId }}
              <span v-if="encounter.admissionTime"> · 入院 {{ fmtDateShanghai(encounter.admissionTime) }}</span>
            </div>
            <div class="patient-card-diagnosis">{{ encounter.admissionDiagnosisName || '未填写诊断' }}</div>
            <div class="patient-card-meta">
              病区 {{ encounter.wardId ? '已分配' : '未登记' }} · 床位 {{ encounter.bedId ? '已分床' : '未分床' }}
            </div>
            <div class="patient-card-foot">
              <span class="patient-card-meta">
                {{ encounter.status === 'DISCHARGED'
                  ? '已出院 · 只读查看结算'
                  : (encounter.encounterId === selectedEncounterId ? '当前选择' : '点击切换') }}
              </span>
            </div>
          </article>
        </div>
      </el-card>

      <div class="summary-grid">
        <el-card shadow="never" class="summary-card">
          <div class="summary-label">已发生费用</div>
          <div class="summary-value">¥{{ moneyText(account?.occurredAmount) }}</div>
          <div class="summary-foot">{{ account?.inpatientNo ?? selectedEncounter?.inpatientNo ?? '—' }}</div>
        </el-card>
        <el-card shadow="never" class="summary-card">
          <div class="summary-label">已结算金额</div>
          <div class="summary-value">¥{{ moneyText(account?.settledAmount) }}</div>
          <div class="summary-foot">只读汇总</div>
        </el-card>
        <el-card shadow="never" class="summary-card">
          <div class="summary-label">待结清金额</div>
          <div class="summary-value">¥{{ moneyText(account?.outstandingAmount) }}</div>
          <div class="summary-foot">未结清费用 {{ unbilledCount }} 项</div>
        </el-card>
        <el-card shadow="never" class="summary-card">
          <div class="summary-label">医保类型</div>
          <div class="summary-value summary-value-text">{{ splitSummary.insuranceLabel }}</div>
          <div class="summary-foot">{{ splitSummary.insuranceType ? '按该医保类型拆分费用' : '医保类型未知，拆分按待确认处理' }}</div>
        </el-card>
        <el-card shadow="never" class="summary-card">
          <div class="summary-label">医保报销金额</div>
          <div class="summary-value">{{ splitMoneyText(splitSummary.reimbursableAmount) }}</div>
          <div class="summary-foot">{{ splitSummary.reimbursableAmount == null ? '拆分确认后显示报销金额' : (hasPendingSplit ? '已拆分部分，待确认费用未计入' : '已拆分费用报销合计') }}</div>
        </el-card>
        <el-card shadow="never" class="summary-card">
          <div class="summary-label">自付金额</div>
          <div class="summary-value">{{ splitMoneyText(splitSummary.selfPayAmount) }}</div>
          <div class="summary-foot">{{ splitSummary.selfPayAmount == null ? '拆分确认后显示自付金额' : (hasPendingSplit ? '已拆分部分，待确认费用未计入' : '已拆分费用自付合计') }}</div>
        </el-card>
        <el-card shadow="never" class="summary-card" :class="{ 'summary-card-warning': hasPendingSplit }">
          <div class="summary-label">待确认拆分金额</div>
          <div class="summary-value">{{ pendingSplitAmount == null ? '—' : `¥${moneyText(pendingSplitAmount)}` }}</div>
          <div class="summary-foot">
            {{ pendingSplitAmount == null ? '暂无费用拆分数据' : (hasPendingSplit ? (splitSummary.pendingCount > 0 ? `${splitSummary.pendingCount} 项费用拆分待确认，确认前不计入报销与自付` : '待确认费用确认前不计入报销与自付') : '费用已全部完成拆分') }}
          </div>
        </el-card>
        <el-card shadow="never" class="summary-card">
          <div class="summary-label">结算与付款状态</div>
          <div class="summary-tags">
            <el-tag :type="statusTone(account?.settlementStatus)" size="small">
              {{ statusLabel(account?.settlementStatus) }}
            </el-tag>
            <el-tag :type="statusTone(account?.payStatus)" size="small">
              {{ statusLabel(account?.payStatus) }}
            </el-tag>
          </div>
          <div class="summary-foot">缴费单 {{ account?.payOrderNo ?? '—' }} · 来源 {{ labelOf(account?.source) }}</div>
          <div class="summary-foot">最近同步 {{ fmtDateTime(account?.lastSyncedAt) }}</div>
        </el-card>
      </div>

      <el-alert
        v-if="hasPendingSplit"
        type="warning"
        show-icon
        :closable="false"
        :title="`有 ¥${moneyText(pendingSplitAmount)} 费用医保拆分待确认`"
        description="待确认费用的自付与医保报销金额尚未确定，页面以「待确认」展示，不按 0 计算；确认拆分后刷新即可看到报销与自付明细。"
      />

      <el-alert
        type="info"
        show-icon
        :closable="false"
        title="公共收银台付款指引"
        description="提交结算批次后，请患者或授权代办前往公共收银台 完成缴费。本页面仅通过 只读刷新付款状态，不会直接变更缴费结果；完成出院时由服务端重新核验实付金额与缴费单归属。"
      />

      <el-card shadow="never" class="discharge-card">
        <template #header>
          <div class="card-head">
            <span>出院门禁检查与流程操作</span>
            <el-space>
              <el-button
                v-if="canInitiateDischarge && !isReadOnly"
                type="primary"
                :disabled="!visibility.canInitiate || saving"
                @click="openInitiate"
              >
                发起出院流程
              </el-button>
              <el-button
                v-if="canCompleteDischarge && !isReadOnly"
                type="success"
                :disabled="!visibility.canComplete || gateIssues.length > 0 || saving"
                @click="completeOpen = true"
              >
                完成出院
              </el-button>
              <el-button
                v-if="canCancelDischarge && !isReadOnly"
                type="warning"
                plain
                :disabled="!visibility.canCancel || saving"
                @click="cancelOpen = true"
              >
                撤销出院与整单退费
              </el-button>
            </el-space>
          </div>
        </template>

        <el-descriptions v-if="discharge" :column="3" border size="small">
          
          <el-descriptions-item label="出院编号">{{ discharge.dischargeNo }}</el-descriptions-item>
          <el-descriptions-item label="流程状态">
            <el-tag :type="statusTone(discharge.status)" size="small">{{ statusLabel(discharge.status) }}</el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="计划出院日期">{{ discharge.plannedDischargeDate ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="出院类型">{{ dischargeTypeLabel(discharge.dischargeType) }}</el-descriptions-item>
          <el-descriptions-item label="发起人/时间">住院医师 · {{ fmtDateTime(discharge.initiatedAt) }}</el-descriptions-item>
          <el-descriptions-item label="结算批次号">{{ discharge.settlementNo ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="缴费单号">{{ discharge.payOrderNo ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="付款人账号">{{ discharge.payerUserId ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="结算金额">¥{{ moneyText(discharge.settlementAmount) }}</el-descriptions-item>
          <el-descriptions-item label="结算状态">
            <el-tag :type="statusTone(discharge.settlementStatus)" size="small">
              {{ statusLabel(discharge.settlementStatus) }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="完成时间">{{ fmtDateTime(discharge.completedAt) }}</el-descriptions-item>
          <el-descriptions-item label="撤销原因">{{ discharge.cancelReason ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="出院小结编号">{{ discharge.dischargeSummaryRecordId ?? '—' }}</el-descriptions-item>
        </el-descriptions>
        <el-empty v-else description="该患者尚未发起出院流程" :image-size="56" />

        <el-alert
          v-if="!isReadOnly && selectedEncounter && gateIssues.length > 0"
          type="warning"
          show-icon
          :closable="false"
          title="暂不能完成出院，尚缺以下事项"
          :description="gateIssues.map((issue) => issue.message).join('；')"
          style="margin-top: 14px"
        />
        <div v-if="!isReadOnly" class="gate-list">
          <div class="gate-item">
            <span class="gate-title">出院小结签字</span>
            <el-tag :type="summarySigned ? 'success' : 'warning'" size="small">
              {{ summaryGateLabel }}
            </el-tag>
            <el-button v-if="!summarySigned" link type="primary" @click="goEmr">前往电子病历处理</el-button>
          </div>
          <div class="gate-item">
            <span class="gate-title">无待校对或执行中的活动医嘱</span>
            <el-tag :type="openOrderCount === 0 ? 'success' : 'warning'" size="small">
              {{ openOrderCount === 0 ? '已满足' : `仍有 ${openOrderCount} 条未停止` }}
            </el-tag>
            <el-button v-if="openOrderCount > 0" link type="primary" @click="goOrders">前往住院医嘱 /orders 处理</el-button>
          </div>
          <div class="gate-item">
            <span class="gate-title">费用结算</span>
            <el-tag :type="unbilledCount === 0 && discharge?.settlementNo ? 'success' : 'warning'" size="small">
              {{ settlementLabel }}
            </el-tag>
            <span v-if="refundPendingCount > 0" class="meta">退款处理中 {{ refundPendingCount }} 项</span>
          </div>
          <div class="gate-item">
            <span class="gate-title">缴费</span>
            <el-tag :type="paymentLabel.startsWith('已缴费') || paymentLabel.startsWith('零费用') ? 'success' : 'warning'" size="small">
              {{ paymentLabel }}
            </el-tag>
            <span class="meta">缴费单 {{ discharge?.payOrderNo ?? account?.payOrderNo ?? '—' }}</span>
          </div>
        </div>
      </el-card>

      <el-card shadow="never" class="discharge-card">
        <template #header>
          <div class="card-head">
            <span>费用分类与日费用构成</span>
            <span class="meta">医保类型：{{ splitSummary.insuranceLabel }}</span>
          </div>
        </template>
        <div class="split-breakdown-grid">
          <div>
            <div class="split-breakdown-title">费用分类明细</div>
            <el-table :data="splitSummary.categories" empty-text="暂无费用分类">
              <el-table-column label="费用分类" min-width="110">
                <template #default="{ row }">
                  {{ row.categoryLabel }}
                  <el-tag v-if="row.hasPending" type="warning" size="small">含待确认</el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="count" label="笔数" width="64" />
              <el-table-column label="分类金额" width="110">
                <template #default="{ row }">¥{{ moneyText(row.amount) }}</template>
              </el-table-column>
              <el-table-column label="自付" width="110">
                <template #default="{ row }">{{ splitMoneyText(row.selfPayAmount) }}</template>
              </el-table-column>
              <el-table-column label="医保报销" width="110">
                <template #default="{ row }">{{ splitMoneyText(row.reimbursableAmount) }}</template>
              </el-table-column>
            </el-table>
          </div>
          <div>
            <div class="split-breakdown-title">日费用构成</div>
            <el-table :data="splitSummary.daily" empty-text="暂无日费用">
              <el-table-column prop="chargeDate" label="计费日期" width="110" />
              <el-table-column label="当日金额" min-width="130">
                <template #default="{ row }">
                  <div>¥{{ moneyText(row.amount) }}</div>
                  <div class="daily-bar-track"><div class="daily-bar" :style="{ width: dailyBarWidth(row.amount) }" /></div>
                </template>
              </el-table-column>
              <el-table-column label="自付" width="110">
                <template #default="{ row }">{{ splitMoneyText(row.selfPayAmount) }}</template>
              </el-table-column>
              <el-table-column label="医保报销" width="110">
                <template #default="{ row }">
                  {{ splitMoneyText(row.reimbursableAmount) }}
                  <el-tag v-if="row.hasPending" type="warning" size="small">含待确认</el-tag>
                </template>
              </el-table-column>
            </el-table>
          </div>
        </div>
      </el-card>

      <el-card shadow="never" class="discharge-card">
        <template #header>
          <div class="card-head">
            <span>费用明细与结算批</span>
            <el-space>
              <el-button
                v-if="canManageCharges && !isReadOnly"
                type="primary"
                plain
                :disabled="!visibility.canGenerateCharges || saving"
                @click="openGenerate"
              >
                生成/重算费用
              </el-button>
              <el-button
                v-if="canManageCharges && !isReadOnly"
                type="primary"
                :disabled="!visibility.canSubmitCharges || saving"
                @click="openSubmit"
              >
                提交结算批次
              </el-button>
            </el-space>
          </div>
        </template>

        <el-table :data="charges" v-loading="loading" empty-text="暂无费用记录">
          <el-table-column prop="chargeDate" label="计费日期" width="120" />
          <el-table-column label="费用项目" min-width="160">
            <template #default="{ row }">
              <div>{{ row.itemName }}</div>
            </template>
          </el-table-column>
          <el-table-column label="费用分类" width="100">
            <template #default="{ row }">
              <el-tag type="info" size="small">{{ chargeRowCategoryLabel(row) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="数量" width="86">
            <template #default="{ row }">{{ row.quantity }} {{ row.unit }}</template>
          </el-table-column>
          <el-table-column label="单价" width="100">
            <template #default="{ row }">¥{{ moneyText(row.unitPrice) }}</template>
          </el-table-column>
          <el-table-column label="金额" width="110">
            <template #default="{ row }">¥{{ moneyText(row.amount) }}</template>
          </el-table-column>
          <el-table-column label="自付" width="110">
            <template #default="{ row }">{{ chargeSplitMoneyText(row, 'selfPayAmount') }}</template>
          </el-table-column>
          <el-table-column label="医保报销" width="110">
            <template #default="{ row }">{{ chargeSplitMoneyText(row, 'reimbursableAmount') }}</template>
          </el-table-column>
          <el-table-column label="状态" width="120">
            <template #default="{ row }">
              <div class="charge-status-tags">
                <el-tag :type="statusTone(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
                <el-tag :type="isChargeSplitPending(row) ? 'warning' : 'success'" size="small">
                  {{ chargeSplitStatusLabel(row) }}
                </el-tag>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="结算批次" min-width="130">
            <template #default="{ row }">{{ row.settlementNo ?? '—' }}</template>
          </el-table-column>
          <el-table-column label="操作" width="150" fixed="right">
            <template #default="{ row }">
              <template v-if="visibility.canMutateCharge(row)">
                <el-button link type="primary" :disabled="saving" @click="openAdjust(row)">调整</el-button>
                <el-button link type="warning" :disabled="saving" @click="openVoid(row)">作废</el-button>
              </template>
              <span v-else class="meta">{{ isReadOnly ? '只读' : '—' }}</span>
            </template>
          </el-table-column>
        </el-table>
      </el-card>
    </div>

    <el-dialog v-model="initiateOpen" title="发起出院流程" width="460px">
      <el-form label-width="110px">
        <el-form-item label="计划出院日期">
          <el-date-picker
            v-model="initiateForm.plannedDischargeDate"
            type="date"
            value-format="YYYY-MM-DD"
            placeholder="选择日期"
            style="width: 100%"
          />
        </el-form-item>
        <el-form-item label="出院类型">
          <el-select v-model="initiateForm.dischargeType" style="width: 100%">
            <el-option v-for="o in DISCHARGE_TYPE_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="initiateForm.dischargeType === 'PENDING_LAB'" label="随访责任人">
          <el-input v-model="initiateForm.followUpOwner" maxlength="64" placeholder="未回结果随访责任人（必填）" />
        </el-form-item>
        <el-form-item v-if="initiateForm.dischargeType === 'PENDING_LAB'" label="随访电话">
          <el-input v-model="initiateForm.followUpPhone" maxlength="32" placeholder="随访联系电话（必填）" />
        </el-form-item>
        <el-form-item v-if="initiateForm.dischargeType === 'AGAINST_ADVICE'" label="告知书签字">
          <el-input v-model="initiateForm.consentDocRef" maxlength="128" placeholder="自动离院告知书签字引用（必填）" />
        </el-form-item>
        <el-form-item label="发起原因">
          <el-input v-model="initiateForm.reason" type="textarea" :rows="3" maxlength="500" show-word-limit
            :placeholder="['DEATH', 'TRANSFER', 'AGAINST_ADVICE'].includes(initiateForm.dischargeType) ? '该类型必须填写原因' : '出院评估/说明'" />
        </el-form-item>
        <el-alert type="info" :closable="false" show-icon
          title="发起后自动停长期医嘱并生成出院护理任务，患者转为待出院状态" />
      </el-form>
      <template #footer>
        <el-button @click="initiateOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitInitiate">确认发起</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="completeOpen" title="完成出院" width="480px">
      <el-alert
        type="warning"
        :closable="false"
        show-icon
        :title="gateIssues.length > 0
          ? `暂不能完成出院：${gateIssues.map((issue) => issue.message).join('；')}`
          : '门禁已满足，服务端将重新核对缴费实付、出院小结签字、活动医嘱与费用结算状态。'"
        style="margin-bottom: 12px"
      />
      <el-input v-model="completeNote" type="textarea" :rows="3" maxlength="500" show-word-limit placeholder="出院核对备注（可选）" />
      <template #footer>
        <el-button @click="completeOpen = false">关闭</el-button>
        <el-button type="success" :loading="saving" @click="submitComplete">确认完成出院</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="cancelOpen" title="撤销出院与整单退费" width="500px">
      <el-alert
        type="warning"
        :closable="false"
        show-icon
        title="已支付结算单将发起整单退费；外部退款超时（50010）时费用会保留在 REFUND_PENDING 并阻断出院，请核对原单后在本弹窗重试。"
        style="margin-bottom: 12px"
      />
      
      <el-input v-model="cancelReason" type="textarea" :rows="3" maxlength="500" show-word-limit placeholder="填写撤销原因（必填，不超过 500 字）" />
      <template #footer>
        <el-button @click="cancelOpen = false">关闭</el-button>
        <el-button type="warning" :loading="saving" @click="submitCancel">确认撤销/重试退费</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="generateOpen" title="生成或重算住院费用" width="460px">
      <el-form label-width="110px">
        <el-form-item label="开始日期">
          <el-date-picker v-model="generateForm.fromDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="结束日期">
          <el-date-picker v-model="generateForm.toDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="重算已有">
          <el-switch v-model="generateForm.forceRecalculate" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="generateOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitGenerate">确认生成</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="submitOpen" title="提交结算批次" width="500px">
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="付款人必须为患者本人或授权代办账号，不得为当前登录医护账号或院内医护目录账号。"
        style="margin-bottom: 12px"
      />
      <el-form label-width="110px">
        <el-form-item label="付款人账号" :error="payerError">
''          <el-select
            v-model="payerUserId"
            filterable
            allow-create
            default-first-option
            placeholder="选择患者本人或录入授权代办账号"
            style="width: 100%"
          >
            <el-option
              v-if="selectedEncounter?.patientId"
              :label="`患者本人（${selectedEncounter.patientName || '患者'}）`"
              :value="String(selectedEncounter.patientId)"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="本批待结费用">
          <span>¥{{ moneyText(charges.filter((item) => item.status === 'UNBILLED').reduce((sum, item) => sum + Number(item.amount || 0), 0)) }}（{{ unbilledCount }} 项）</span>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="submitOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" :disabled="Boolean(payerError) || !payerUserId.trim()" @click="submitSettlement">
          确认提交结算批次
        </el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="voidOpen" title="作废待结算费用" width="460px">
      <div class="meta" style="margin-bottom: 8px">
        {{ voidTarget?.itemName }} · ¥{{ moneyText(voidTarget?.amount) }} · 版本 {{ voidTarget?.version }}
      </div>
      <el-input v-model="voidReason" type="textarea" :rows="3" maxlength="500" show-word-limit placeholder="填写作废原因（必填）" />
      <template #footer>
        <el-button @click="voidOpen = false">取消</el-button>
        <el-button type="warning" :loading="saving" @click="submitVoid">确认作废</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="adjustOpen" title="调整待结算费用" width="480px">
      <div class="meta" style="margin-bottom: 8px">
        {{ adjustTarget?.itemName }} · 版本 {{ adjustTarget?.version }}
      </div>
      <el-form label-width="100px">
        <el-form-item label="数量">
          <el-input v-model="adjustForm.quantity" placeholder="正数，最多 3 位小数" />
        </el-form-item>
        <el-form-item label="单价">
          <el-input v-model="adjustForm.unitPrice" placeholder="非负，最多 2 位小数" />
        </el-form-item>
        <el-form-item label="金额">
          <el-input v-model="adjustForm.amount" placeholder="必须等于数量 × 单价（两位小数）" />
        </el-form-item>
        <el-form-item label="调整原因">
          <el-input v-model="adjustForm.reason" type="textarea" :rows="2" maxlength="500" show-word-limit placeholder="必填" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="adjustOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitAdjust">确认调整</el-button>
      </template>
    </el-dialog>
  </AppShell>
</template>

<style scoped>
.discharge-page {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.discharge-alert {
  margin-bottom: 2px;
}

.discharge-card {
  border-radius: var(--radius-lg);
}

.card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  font-weight: 600;
}

.patient-cards-head {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
}

.patient-cards-count {
  color: var(--muted);
  font-size: 12px;
  font-weight: 400;
  font-variant-numeric: tabular-nums;
}

.patient-card-filters {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 10px;
}

.patient-card-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
  gap: 10px;
}

.patient-card-item {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 12px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--bg);
  color: var(--fg);
  cursor: pointer;
  transition:
    border-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    background-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    box-shadow var(--duration-fast, 140ms) var(--ease-out, ease-out),
    transform var(--duration-fast, 140ms) var(--ease-out, ease-out);
}

.patient-card-item:hover {
  border-color: var(--accent);
  box-shadow: var(--shadow-sm);
}

.patient-card-item:active {
  transform: translateY(0.5px);
}

.patient-card-item.is-selected {
  border-color: var(--accent);
  background: var(--accent-light);
  box-shadow: 0 0 0 2px var(--accent-soft);
}

.patient-card-item.is-disabled {
  opacity: 0.65;
  cursor: not-allowed;
}

.patient-card-item:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

.patient-card-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.patient-card-no {
  min-width: 0;
  color: var(--fg);
  font-family: var(--font-mono);
  font-variant-numeric: tabular-nums;
  font-size: 12px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.patient-card-meta {
  color: var(--muted);
  font-size: 11px;
  line-height: 1.5;
}

.patient-card-diagnosis {
  min-height: 2.9em;
  color: var(--fg);
  font-size: 12px;
  font-weight: 600;
  line-height: 1.45;
}

.patient-card-foot {
  display: flex;
  justify-content: flex-end;
  margin-top: 2px;
}

.patient-cards-empty {
  margin: 0;
  padding: 18px 8px;
  border: 1px dashed var(--border);
  border-radius: var(--radius-md);
  background: var(--bg);
  color: var(--muted);
  font-size: 12px;
  text-align: center;
}

.meta {
  font-size: 12px;
  color: var(--muted);
}

.summary-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 14px;
}

.summary-card {
  border-radius: var(--radius-lg);
  background: var(--surface);
}

.summary-label {
  font-size: 12px;
  color: var(--muted);
  margin-bottom: 6px;
}

.summary-value {
  font-size: 22px;
  font-weight: 700;
  margin-bottom: 6px;
  font-variant-numeric: tabular-nums;
  font-family: var(--font-mono);
}

.summary-tags {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
  margin-bottom: 6px;
}

.summary-foot {
  font-size: 12px;
  color: var(--muted);
  line-height: 1.6;
  word-break: break-all;
  font-variant-numeric: tabular-nums;
}

.summary-value-text {
  font-size: 18px;
}

.summary-card-warning {
  border-color: color-mix(in oklch, var(--warning) 35%, var(--border));
}

.split-breakdown-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 18px;
}

.split-breakdown-title {
  font-size: 13px;
  font-weight: 600;
  margin-bottom: 8px;
}

.daily-bar-track {
  height: 5px;
  margin-top: 4px;
  border-radius: 3px;
  background: var(--accent-soft);
  overflow: hidden;
}

.daily-bar {
  height: 100%;
  border-radius: 3px;
  background: var(--accent);
  transition: width var(--duration-base, 220ms) var(--ease-out, ease-out);
}

.charge-status-tags {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 4px;
}

.gate-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-top: 14px;
}

.gate-item {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface-subtle, var(--bg));
  font-variant-numeric: tabular-nums;
}

.gate-title {
  min-width: 240px;
  font-size: 13px;
}

.discharge-page :deep(.el-button:focus-visible) {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

@media (max-width: 1080px) {
  .summary-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .split-breakdown-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 640px) {
  .patient-card-grid {
    grid-template-columns: 1fr;
  }

  .patient-card-filters :deep(.el-input),
  .patient-card-filters :deep(.el-select) {
    width: 100% !important;
  }

  .summary-grid {
    grid-template-columns: 1fr;
  }

  .gate-title {
    min-width: 0;
    width: 100%;
  }
}

@media (prefers-reduced-motion: reduce) {
  .patient-card-item,
  .daily-bar {
    transition: none;
  }

  .patient-card-item:active {
    transform: none;
  }
}
</style>
