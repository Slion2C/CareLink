import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  ORDER_ITEM_CATALOG,
  ORDER_ITEM_TYPES,
  ORDER_ITEM_TYPE_LABELS,
  completeOrderItem,
  orderItemTypeLabel,
  suggestOrderItems,
  type OrderItemCompletion,
  type OrderItemTemplate,
  type OrderItemType,
} from '@/components/orders/orderItemCatalog'
import {
  handleOrderItemKeydown,
  resolveItemNameChange,
} from '@/components/orders/orderItemInteraction'
import {
  createOrderCreateCoordinator,
  filterOrderPatientCards,
  resolveOrderEncounterId,
} from '@/components/orders/orderPatientCards'
import { fetchEncounter, type Encounter } from '@/api/encounters'
import { classifyVerifyFailure, useOrders, type Order, type OrderCreateRequest } from '@/composables/useOrders'
import { useRolePermissions } from '@/composables/useRolePermissions'
import { orderActionVisibility } from '@/composables/useOrders'
import { parseIntent, confirmIntent, type IntentResult } from '@/api/ai'
import { stableWriteKey, emptyWriteKey } from '@/utils/stableWriteKey'
import { useWardNames } from '@/composables/useWardNames'
import { displayName, fmtDateShanghai, fmtDateTime, frequencyLabel as sharedFrequencyLabel, labelOf, nameWithId } from '@/utils/labels'
import { consumePendingAiPrefill, readPendingAiPrefill } from '@/stores/aiPrefill'
import { toUserErrorMessage } from '@/utils/userErrorMessage'
import { groupOrdersByType } from '@/components/orders/orderQueue'
import {
  batchDraftSummary,
  buildBatchConfirmOverrides,
  initialBatchDraftEdits,
  isOrderDraftAction,
  type BatchDraftEdit,
} from '@/components/orders/batchOrderDraft'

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

export function formatOrderRouteLabel(code: string): string {
  const normalized = String(code ?? '').trim().toUpperCase()
  if (!normalized) return '未知途径'
  if (normalized === 'INHALE') return '雾化吸入 INH'
  return ROUTE_OPTIONS.find((option) => option.value === normalized)?.label ?? '未知途径'
}

export function resolveExecutionPlanDrawerHint(
  status: string | null | undefined,
  planCount: number,
  canGoNursing: boolean,
): string {
  const normalized = (status ?? '').trim().toUpperCase()
  if (normalized === 'ACTIVE') {
    if (planCount > 0) {
      return canGoNursing
        ? '医嘱已生效并拆解执行计划，请前往「护理执行」页执行或派工。'
        : '医嘱已生效并拆解执行计划；实际执行由护士在「护理执行」页完成（医生端仅查看计划与停嘱，如需体验可在左下角切换至护士/护士长角色）。'
    }
    // 校对通过时后端同事务物化计划（所有类型至少一条），执行中为空属存量/异常数据，
    // 不能再以「无可拆解计划」掩盖，须明确提示核查。
    return '该医嘱已校对生效，但未查到执行计划；请关闭抽屉刷新后重试，若仍为空请联系管理员核查该医嘱的计划生成记录。'
  }
  if (normalized === 'PENDING_VERIFY') {
    return '该医嘱待护士校对，尚未生成执行计划；校对通过后将自动拆解生成执行计划，并下发至护士端执行。'
  }
  if (normalized === 'DRAFT') {
    return '该医嘱为草稿，尚未提交校对，未生成执行计划；提交并校对通过后将自动拆解生成执行计划，并下发至护士端执行。'
  }
  if (normalized === 'RETURNED') {
    return '该医嘱已被护士驳回，尚未生成执行计划；修改后重新提交并校对通过后将自动拆解生成执行计划。'
  }
  if (normalized === 'STOPPED') {
    return '该医嘱已停止，下方仅展示历史执行计划记录。'
  }
  if (normalized === 'CANCELLED' || normalized === 'COMPLETED') {
    return '该医嘱已结束，下方仅展示执行计划记录。'
  }
  return '医嘱校对通过后生成执行计划，由护士在「护理执行」页执行。'
}

/** 执行计划表空态文案：按医嘱状态说明为何为空，不再统一显示「暂无数据」。 */
export function resolveExecutionPlanEmptyText(status: string | null | undefined): string {
  const normalized = (status ?? '').trim().toUpperCase()
  switch (normalized) {
    case 'PENDING_VERIFY':
      return '待护士校对，尚未生成执行计划'
    case 'DRAFT':
      return '草稿尚未提交校对，未生成执行计划'
    case 'RETURNED':
      return '已被护士驳回，未生成执行计划'
    case 'ACTIVE':
      return '已生效但未查到执行计划，请刷新后重试'
    case 'STOPPED':
    case 'COMPLETED':
    case 'CANCELLED':
      return '无历史执行计划记录'
    default:
      return '暂无执行计划'
  }
}

export function useOrderManagement() {
const route = useRoute()
const router = useRouter()
const orders = useOrders()
const auth = useRolePermissions()
const { canManageOrders, canVerifyOrders, canDoctorServiceRecommendation } = auth
const canGoNursing = computed(() => auth.canExecuteNursingTasks.value || auth.canAssignNursingTasks.value)

const createOpen = ref(false)
const planOpen = ref(false)
const stopOpen = ref(false)
const cancelOpen = ref(false)
const rejectOpen = ref(false)
const activeOrder = ref<Order | null>(null)
const reason = ref('')
const skinTestOpen = ref(false)
const skinTestTarget = ref<{ order: Order; itemId: string; itemName: string } | null>(null)
const skinTestResult = ref<'NEGATIVE' | 'POSITIVE'>('NEGATIVE')
const patientKeyword = ref('')
const wardFilter = ref('')
const { wardLabel, loadWardNames } = useWardNames()
const openingEncounterId = ref<string | null>(null)
const serviceRecommendOpen = ref(false)
const pendingBatchPrefill = readPendingAiPrefill()
const batchText = ref(pendingBatchPrefill?.payload?.form === 'batch-orders'
  ? pendingBatchPrefill.payload.batchText || ''
  : '')
const batchParsing = ref(false)
const batchConfirming = ref(false)
const batchIntent = ref<IntentResult | null>(null)
const batchSelected = ref<string[]>([])
const batchEdits = ref<Record<string, BatchDraftEdit>>({})
function consumeAiPrefill() {
  const action = consumePendingAiPrefill((item) => item.payload?.form === 'batch-orders')
  if (!action) return
  batchText.value = action.payload.batchText || ''
}

async function parseBatch() {
  if (!selectedEncounter.value) return
  batchParsing.value = true
  try {
    batchIntent.value = await parseIntent(selectedEncounter.value.encounterId, batchText.value.trim(), null, stableWriteKey(emptyWriteKey(), 'batch-parse'))
    batchSelected.value = batchIntent.value.actions.map((a) => a.actionId)
    batchEdits.value = initialBatchDraftEdits(batchIntent.value.actions)
    ElMessage.success(`已拆成 ${batchIntent.value.actions.length} 条任务`)
  } catch (e) { ElMessage.error(toUserErrorMessage(e, '解析失败')) } finally { batchParsing.value = false }
}
async function confirmBatch() {
  if (!batchIntent.value) return
  batchConfirming.value = true
  try {
    const overrides = buildBatchConfirmOverrides(batchIntent.value.actions, batchSelected.value, batchEdits.value)
    await confirmIntent(batchIntent.value.intentId, batchSelected.value, stableWriteKey(emptyWriteKey(), 'batch-confirm'), overrides)
    ElMessage.success('医嘱草稿已生成，请逐条核对后提交校对')
    batchIntent.value = null; batchSelected.value = []; batchEdits.value = {}; batchText.value = ''
    await orders.loadOrders()
  } catch (e) { ElMessage.error(toUserErrorMessage(e, '生成失败')) } finally { batchConfirming.value = false }
}

function createDefaultOrderForm(): OrderCreateRequest {
  return {
    orderType: 'LONG',
    startTime: new Date().toISOString(),
    source: 'MANUAL',
    debtBypassFlag: false,
    isVerbal: false,
    debtBypassReason: '',
    emergencyReason: '',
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
  }
}

const form = reactive<OrderCreateRequest>(createDefaultOrderForm())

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

const NON_DRUG_ITEM_TYPES: readonly OrderItemType[] = [
  'LAB', 'EXAM', 'TREATMENT', 'NURSING', 'CONSULT',
]

function currentItemType(): OrderItemType {
  const raw = form.items[0]?.itemType
  return ORDER_ITEM_TYPES.includes(raw as OrderItemType) ? raw as OrderItemType : 'DRUG'
}

const itemSuggestionsClosed = ref(false)
const highlightedSuggestionIndex = ref(0)
const suggestionListRef = ref<HTMLUListElement | null>(null)
let applyingCompletion = false
let itemBlurTimer: ReturnType<typeof setTimeout> | null = null

const itemSuggestions = computed<OrderItemTemplate[]>(() => {
  if (itemSuggestionsClosed.value) {
    return []
  }
  const keyword = (form.items[0]?.itemName ?? '').trim()
  if (!keyword) {
    return []
  }
  const itemType = currentItemType()
  return suggestOrderItems(keyword, 8, itemType)
})

const itemCompletionPreview = computed<OrderItemCompletion | null>(() => {
  const keyword = (form.items[0]?.itemName ?? '').trim()
  if (!keyword) {
    return null
  }
  const itemType = currentItemType()
  const completion = completeOrderItem(keyword, 8, itemType)
  return completion.source === 'none' ? null : completion
})

function suggestionOptionId(index: number) {
  return `order-item-suggestion-${index}`
}

const highlightedSuggestionId = computed(() =>
  itemSuggestions.value.length > 0
    ? suggestionOptionId(highlightedSuggestionIndex.value)
    : undefined,
)

watch([highlightedSuggestionIndex, itemSuggestions], async () => {
  await nextTick()
  const active = suggestionListRef.value?.querySelector('.suggestion-item.active')
  active?.scrollIntoView?.({ block: 'nearest' })
})

function routeLabel(code: string) {
  return code ? formatOrderRouteLabel(code) : ''
}

function routePreviewLabel(code: string) {
  return code ? routeLabel(code) : '不适用（非药品项目）'
}

function frequencyLabel(code?: string | null) {
  if (!code) return '未指定频次'
  return FREQUENCY_OPTIONS.find((option) => option.value === code)?.label
    ?? sharedFrequencyLabel(code)
}

function applyCompletion(completion: OrderItemCompletion) {
  if (completion.source === 'none') {
    return
  }
  const item = form.items[0]
  if (!item) {
    return
  }
  applyingCompletion = true
  try {
    item.itemType = completion.itemType
    item.itemName = completion.itemName
    item.itemCode = completion.itemCode
    item.routeCode = completion.routeCode
    item.frequencyCode = completion.frequencyCode
    item.unit = completion.unit
    item.unitPrice = completion.unitPrice
    item.durationDays = completion.durationDays
    item.highRisk = completion.highRisk
    item.skinTestRequired = completion.skinTestRequired
  } finally {
    applyingCompletion = false
  }
}

watch(
  () => form.items[0]?.itemName ?? '',
  (value) => {
    if (applyingCompletion) {
      return
    }
    highlightedSuggestionIndex.value = 0
    itemSuggestionsClosed.value = false
    const itemType = currentItemType()
    const decision = resolveItemNameChange(value, itemType)
    if (decision.clearItemCode) {
      if (form.items[0]) {
        form.items[0].itemCode = ''
      }
      itemSuggestionsClosed.value = true
      return
    }
    if (decision.completion) {
      applyCompletion(decision.completion)
      itemSuggestionsClosed.value = true
    }
  },
  { flush: 'sync' },
)

watch(
  () => form.items[0]?.itemType ?? 'DRUG',
  (value) => {
    if (applyingCompletion) {
      return
    }
    highlightedSuggestionIndex.value = 0
    itemSuggestionsClosed.value = false
    const item = form.items[0]
    if (!item) {
      return
    }
    const nextType = ORDER_ITEM_TYPES.includes(value as OrderItemType)
      ? value as OrderItemType
      : 'DRUG'
    if (NON_DRUG_ITEM_TYPES.includes(nextType)) {
      item.routeCode = ''
    } else if (!item.routeCode) {
      item.routeCode = 'IVGTT'
    }
    const currentCode = (item.itemCode ?? '').trim().toLowerCase()
    if (!currentCode) {
      return
    }
    const template = ORDER_ITEM_CATALOG.find(
      (row) => row.itemCode.trim().toLowerCase() === currentCode,
    )
    if (template && template.itemType !== nextType) {
      item.itemCode = ''
    }
  },
  { flush: 'sync' },
)

function applySuggestion(item: OrderItemTemplate) {
  applyCompletion(completeOrderItem(item.itemName, 8, item.itemType))
  itemSuggestionsClosed.value = true
}

function onItemNameFocus() {
  if (itemBlurTimer) {
    clearTimeout(itemBlurTimer)
    itemBlurTimer = null
  }
  if (itemSuggestionsClosed.value) {
    const keyword = (form.items[0]?.itemName ?? '').trim()
    const itemType = currentItemType()
    if (keyword && suggestOrderItems(keyword, 1, itemType).length) {
      itemSuggestionsClosed.value = false
    }
  }
}

function onItemNameBlur() {
  if (itemBlurTimer) {
    clearTimeout(itemBlurTimer)
  }
  itemBlurTimer = setTimeout(() => {
    itemSuggestionsClosed.value = true
    itemBlurTimer = null
  }, 120)
}

function onItemNameKeydown(event: KeyboardEvent) {
  // IME 组合态直接返回；非组合态由 handleOrderItemKeydown 统一执行 preventDefault 与补全判定。
  if (event.isComposing || event.keyCode === 229) {
    return
  }
  const outcome = handleOrderItemKeydown(event, {
    itemName: form.items[0]?.itemName ?? '',
    suggestions: itemSuggestions.value,
    highlightedIndex: highlightedSuggestionIndex.value,
    itemType: currentItemType(),
  })
  if (outcome.highlightedIndex !== highlightedSuggestionIndex.value) {
    highlightedSuggestionIndex.value = outcome.highlightedIndex
  }
  if (outcome.completion) {
    applyCompletion(outcome.completion)
  }
  if (outcome.closeSuggestions) {
    itemSuggestionsClosed.value = true
  }
}

onBeforeUnmount(() => {
  if (itemBlurTimer) {
    clearTimeout(itemBlurTimer)
  }
})

// 组间顺序由组内最高优先级决定、组内待校对优先：待校对 STAT 不会被长期组（含已取消/草稿）压到底部。
const groupedOrders = computed(() => groupOrdersByType(orders.orders.value))
const orderSummary = computed(() => ({
  active: orders.orders.value.filter((o) => o.status === 'ACTIVE').length,
  pending: orders.orders.value.filter((o) => o.status === 'PENDING_VERIFY').length,
  returned: orders.orders.value.filter((o) => o.status === 'RETURNED').length,
}))
const filteredPatientEncounters = computed(() => filterOrderPatientCards(
  orders.encounters.value,
  { keyword: patientKeyword.value, wardId: wardFilter.value },
))
const wardOptions = computed(() => {
  const wardIds = new Set<string>()
  for (const encounter of orders.encounters.value) {
    const id = String(encounter.wardId ?? '').trim()
    if (id) {
      wardIds.add(id)
    }
  }
  return [...wardIds].sort((left, right) => left.localeCompare(right))
})
const selectedEncounter = computed(
  () => orders.encounters.value.find((item) => item.encounterId === orders.selectedEncounterId.value) ?? null,
)
// 预选患者不在已加载列表时单查住院详情，标题显示姓名+住院号，绝不显示 encounterId
const presetEncounter = ref<Encounter | null>(null)
let presetSeq = 0
watch(
  () => [orders.selectedEncounterId.value, selectedEncounter.value?.encounterId ?? ''] as const,
  async ([encounterId, listedId]) => {
    const seq = ++presetSeq
    if (!encounterId || listedId) {
      presetEncounter.value = null
      return
    }
    if (presetEncounter.value?.encounterId !== encounterId) {
      presetEncounter.value = null
    }
    try {
      const detail = await fetchEncounter(encounterId)
      if (seq === presetSeq && orders.selectedEncounterId.value === encounterId) {
        presetEncounter.value = detail
      }
    } catch {
      // 查询失败保留占位标题，不回退显示内部编号
      if (seq === presetSeq) presetEncounter.value = null
    }
  },
  { immediate: true },
)
const presetPatientTitle = computed(() => {
  const detail = presetEncounter.value
  if (!detail) return '当前指定患者'
  const name = detail.patientName?.trim()
  return name ? `${name} · 住院号 ${detail.inpatientNo}` : `住院号 ${detail.inpatientNo}`
})
const createDialogTitle = computed(() => (
  selectedEncounter.value
    ? `开立医嘱 · ${selectedEncounter.value.inpatientNo} ${displayName(selectedEncounter.value.patientName)}`
    : '开立医嘱'
))

function resetCreateForm() {
  if (itemBlurTimer) {
    clearTimeout(itemBlurTimer)
    itemBlurTimer = null
  }
  applyingCompletion = true
  try {
    Object.assign(form, createDefaultOrderForm())
  } finally {
    applyingCompletion = false
  }
  highlightedSuggestionIndex.value = 0
  itemSuggestionsClosed.value = true
}

const createOpenCoordinator = createOrderCreateCoordinator({
  getSelectedEncounterId: () => orders.selectedEncounterId.value,
  setSelectedEncounterId: (encounterId) => {
    orders.selectedEncounterId.value = encounterId
  },
  getOpeningEncounterId: () => openingEncounterId.value,
  setOpeningEncounterId: (encounterId) => {
    openingEncounterId.value = encounterId
  },
  loadOrders: () => orders.loadOrders(),
  getErrorMessage: () => orders.errorMessage.value,
  onError: (message) => {
    ElMessage.error(message)
  },
  resetCreateForm: () => resetCreateForm(),
  clearPreviewPlans: () => {
    orders.previewPlans.value = []
  },
  openCreateDialog: () => {
    createOpen.value = true
  },
})

const TYPE_LABELS: Record<string, string> = { LONG: '长期', STAT: '临时', PRN: '备用' }
const STATUS_LABELS: Record<string, string> = {
  DRAFT: '草稿', PENDING_VERIFY: '待护士校对', ACTIVE: '执行中', COMPLETED: '已完成',
  STOPPED: '已停止', RETURNED: '已驳回', CANCELLED: '已取消',
}
function orderContent(order: Order) {
  return (order.items ?? [])
    .map((i) => [
      i.itemName,
      i.dosage,
      i.routeCode ? routeLabel(i.routeCode) : '',
      i.frequencyCode ? frequencyLabel(i.frequencyCode) : '',
      i.durationDays ? `疗程 ${i.durationDays} 天` : '',
    ].filter(Boolean).join(' '))
    .join('；') || '—'
}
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
      canManageCareAssessment: false,
      canDoctorServiceRecommendation: false,
    },
    order.status,
  )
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

const planDrawerHint = computed(() => resolveExecutionPlanDrawerHint(
  orders.detail.value?.status ?? activeOrder.value?.status,
  orders.detail.value?.executionPlans?.length ?? 0,
  canGoNursing.value,
))

const planDrawerEmptyText = computed(() => resolveExecutionPlanEmptyText(
  orders.detail.value?.status ?? activeOrder.value?.status,
))

function goNursingWorkbench() {
  planOpen.value = false
  void router.push('/nursing')
}

function gateReasonError(): string | null {
  if (form.debtBypassFlag && !form.debtBypassReason?.trim()) return '申请欠费绕过必须填写欠费绕过理由'
  if (form.isVerbal && !form.emergencyReason?.trim() && !form.debtBypassReason?.trim()) {
    return '口头抢救医嘱必须填写急诊抢救理由'
  }
  return null
}

function skinTestItems(order: Order) {
  return (order.items ?? []).filter((item) => item.skinTestRequired)
}

function skinTestLabel(result?: string | null) {
  if (result === 'NEGATIVE') return '皮试阴性'
  if (result === 'POSITIVE') return '皮试阳性'
  return '皮试待检'
}

function openSkinTest(order: Order, itemId: string, itemName: string) {
  skinTestTarget.value = { order, itemId, itemName }
  skinTestResult.value = 'NEGATIVE'
  skinTestOpen.value = true
}

async function confirmSkinTest() {
  if (!skinTestTarget.value) return
  try {
    await orders.recordSkinTest(skinTestTarget.value.order, skinTestTarget.value.itemId, skinTestResult.value)
    skinTestOpen.value = false
    ElMessage.success(skinTestResult.value === 'NEGATIVE' ? '皮试阴性已录入，可校对通过' : '皮试阳性已录入，校对将被拦截，请通知医生更换药品')
  } catch {
    ElMessage.error(orders.errorMessage.value || '皮试结果录入失败')
  }
}

async function preview() {
  const gateError = gateReasonError()
  if (gateError) { ElMessage.warning(gateError); return }
  try {
    await orders.previewOrder(form)
    ElMessage.success('已生成拆分预览')
  } catch {
    ElMessage.error(orders.errorMessage.value || '预览失败')
  }
}

function isModerateAllergyWarning(message: string): boolean {
  return !message.includes('过敏硬拦截')
    && (message.includes('请填写确认理由') || message.includes('过敏交叉'))
}

async function promptSubmitReason(message: string): Promise<string | null> {
  try {
    const { value } = await ElMessageBox.prompt(message, '过敏交叉警告', {
      type: 'warning',
      inputPlaceholder: '填写确认理由（如已与开立医生核实、皮试阴性）',
      inputValidator: (v: string) => (v?.trim() ? true : '确认理由不能为空'),
      confirmButtonText: '确认提交',
      cancelButtonText: '取消',
    })
    return value.trim()
  } catch (retryError) {
    if (retryError !== 'cancel' && retryError !== 'close') {
      await ElMessageBox.alert(orders.errorMessage.value || '医嘱提交未通过', '医嘱提交未通过', { type: 'warning' })
    }
    return null
  }
}

async function submitOrderWithAllergyRetry(order: Order): Promise<boolean> {
  try {
    await orders.submitOrder(order)
    return true
  } catch (error) {
    const message = orders.errorMessage.value || (error instanceof Error ? error.message : '')
    if (!isModerateAllergyWarning(message)) {
      ElMessage.error(orders.errorMessage.value || '提交失败')
      return false
    }
    const reason = await promptSubmitReason(message)
    if (!reason) {
      return false
    }
    try {
      await orders.submitOrder(order, reason)
      return true
    } catch {
      ElMessage.error(orders.errorMessage.value || '提交失败')
      return false
    }
  }
}

async function createFormal() {
  const gateError = gateReasonError()
  if (gateError) { ElMessage.warning(gateError); return }
  try {
    const created = await orders.createOrder(form)
    if (!await submitOrderWithAllergyRetry(created)) {
      return
    }
    createOpen.value = false
    orders.previewPlans.value = []
    ElMessage.success('医嘱已开立并提交校对')
  } catch {
    ElMessage.error(orders.errorMessage.value || '开立失败')
  }
}

async function submit(order: Order) {
  if (await submitOrderWithAllergyRetry(order)) {
    ElMessage.success('已提交校对')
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
      const message = orders.errorMessage.value || '校对被拦截'
      // 中/轻度过敏交叉警告：填确认理由后带 comment 重试；重度硬拦截无此入口。
      if (message.includes('请填写确认理由')) {
        try {
          const { value } = await ElMessageBox.prompt(message, '过敏交叉警告', {
            type: 'warning',
            inputPlaceholder: '填写确认理由（如已与开立医生核实、皮试阴性）',
            inputValidator: (v: string) => (v?.trim() ? true : '确认理由不能为空'),
            confirmButtonText: '确认校对',
            cancelButtonText: '取消',
          })
          await orders.verifyOrder(order, value.trim())
          ElMessage.success('校对通过')
        } catch (retryError) {
          if (retryError !== 'cancel' && retryError !== 'close') {
            await ElMessageBox.alert(orders.errorMessage.value || '校对被拦截', '医嘱校对未通过', { type: 'warning' })
          }
        }
        return
      }
      await ElMessageBox.alert(message, '医嘱校对未通过', { type: 'warning' })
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
    ElMessage.success('已停止医嘱，未执行部分的费用将自动退回')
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

  return {
    route,
    orders,
    canManageOrders,
    canVerifyOrders,
    canDoctorServiceRecommendation,
    canGoNursing,
    planDrawerHint,
    planDrawerEmptyText,
    goNursingWorkbench,
    createOpen,
    planOpen,
    stopOpen,
    cancelOpen,
    rejectOpen,
    activeOrder,
    reason,
    skinTestOpen,
    skinTestTarget,
    skinTestResult,
    patientKeyword,
    wardFilter,
    wardLabel,
    loadWardNames,
    openingEncounterId,
    serviceRecommendOpen,
    batchText,
    batchParsing,
    batchConfirming,
    batchIntent,
    batchSelected,
    batchEdits,
    consumeAiPrefill,
    parseBatch,
    confirmBatch,
    createDefaultOrderForm,
    form,
    ROUTE_OPTIONS,
    FREQUENCY_OPTIONS,
    NON_DRUG_ITEM_TYPES,
    currentItemType,
    itemSuggestionsClosed,
    highlightedSuggestionIndex,
    suggestionListRef,
    itemSuggestions,
    itemCompletionPreview,
    suggestionOptionId,
    highlightedSuggestionId,
    routeLabel,
    routePreviewLabel,
    frequencyLabel,
    applyCompletion,
    applySuggestion,
    onItemNameFocus,
    onItemNameBlur,
    onItemNameKeydown,
    groupedOrders,
    orderSummary,
    filteredPatientEncounters,
    wardOptions,
    selectedEncounter,
    presetEncounter,
    presetPatientTitle,
    createDialogTitle,
    resetCreateForm,
    createOpenCoordinator,
    TYPE_LABELS,
    STATUS_LABELS,
    orderContent,
    hasItemFlag,
    actions,
    applyFilter,
    showPlans,
    gateReasonError,
    skinTestItems,
    skinTestLabel,
    openSkinTest,
    confirmSkinTest,
    preview,
    createFormal,
    submit,
    verify,
    openReason,
    confirmStop,
    confirmCancel,
    confirmReject,
  }
}
