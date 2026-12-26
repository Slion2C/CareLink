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


export function useDischargeSettlement() {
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
watch([() => adjustForm.quantity, () => adjustForm.unitPrice], ([quantity, unitPrice]) => {
  if (!adjustOpen.value) {
    return
  }
  const qty = Number(quantity)
  const price = Number(unitPrice)
  if (!Number.isFinite(qty) || !Number.isFinite(price) || qty <= 0 || price < 0) {
    return
  }
  adjustForm.amount = (Math.round((qty * price + Number.EPSILON) * 100) / 100).toFixed(2)
}, { flush: 'sync' })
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
    return `未签字（${labelOf(summaryStatus.value)}）`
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
  } else {
    ElMessage.error(errorMessage.value || '操作失败')
  }
}

async function submitComplete() {
  const result = await complete(completeNote.value)
  if (result) {
    completeOpen.value = false
    completeNote.value = ''
    ElMessage.success('已完成出院并释放床位')
  } else {
    ElMessage.error(errorMessage.value || '操作失败')
  }
}

async function submitCancel() {
  const result = await cancel(cancelReason.value)
  if (result) {
    cancelOpen.value = false
    cancelReason.value = ''
    ElMessage.success('已撤销出院流程')
  } else {
    ElMessage.error(errorMessage.value || '操作失败')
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
  } else {
    ElMessage.error(errorMessage.value || '操作失败')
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
  } else {
    ElMessage.error(errorMessage.value || '操作失败')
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
  } else {
    ElMessage.error(errorMessage.value || '操作失败')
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
  } else {
    ElMessage.error(errorMessage.value || '操作失败')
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

const { wardLabel, loadWardNames } = useWardNames()

  return { splitMoneyText, chargeSplitMoneyText, chargeRowCategoryLabel, chargeSplitStatusLabel, isChargeSplitPending, buildChargeSplitSummary, route, router, auth, canInitiateDischarge, canManageCharges, canCompleteDischarge, canCancelDischarge, encounters, selectedEncounterId, selectedEncounter, discharge, charges, account, summarySigned, summaryStatus, openOrderCount, loading, saving, errorMessage, lastErrorCode, visibility, loadEncounters, selectEncounter, refreshAccount, refreshCurrent, initiate, submitCharges, complete, cancel, generateCharges, voidCharge, adjustCharge, initiateOpen, initiateForm, DISCHARGE_TYPE_OPTIONS, dischargeTypeLabel, completeOpen, completeNote, cancelOpen, cancelReason, generateOpen, generateForm, submitOpen, payerUserId, voidOpen, voidTarget, voidReason, adjustOpen, adjustTarget, adjustForm, payerError, refundPendingCount, splitSummary, pendingSplitAmount, hasPendingSplit, maxDailyAmount, dailyBarWidth, unbilledCount, isReadOnly, gateInput, gateIssues, settlementLabel, paymentLabel, summaryGateLabel, patientKeyword, wardFilter, statusFilter, filteredEncounters, wardOptions, todayText, moneyText, STATUS_LABEL, statusLabel, statusTone, changeEncounter, doRefreshAccount, doRefreshCurrent, openInitiate, submitInitiate, submitComplete, submitCancel, openGenerate, submitGenerate, openSubmit, submitSettlement, openVoid, submitVoid, openAdjust, submitAdjust, goEmr, goOrders, wardLabel, loadWardNames }
}
