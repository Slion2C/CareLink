<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppShell from '@/components/AppShell.vue'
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
import ServiceRecommendationDrawer from '@/components/nursing/ServiceRecommendationDrawer.vue'
import { displayName, fmtDateShanghai, fmtDateTime, frequencyLabel as sharedFrequencyLabel, labelOf, nameWithId } from '@/utils/labels'
import { groupOrdersByType } from '@/components/orders/orderQueue'
import {
  batchDraftSummary,
  buildBatchConfirmOverrides,
  initialBatchDraftEdits,
  isOrderDraftAction,
  type BatchDraftEdit,
} from '@/components/orders/batchOrderDraft'

const route = useRoute()
const orders = useOrders()
const { canManageOrders, canVerifyOrders, canDoctorServiceRecommendation } = useRolePermissions()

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
const batchText = ref(sessionStorage.getItem('ai-pending-prefill') ? '' : '')
const batchParsing = ref(false)
const batchConfirming = ref(false)
const batchIntent = ref<IntentResult | null>(null)
const batchSelected = ref<string[]>([])
const batchEdits = ref<Record<string, BatchDraftEdit>>({})
function consumeAiPrefill() {
  const raw = sessionStorage.getItem('ai-pending-prefill')
  if (!raw) return
  try {
    const action = JSON.parse(raw)
    if (action?.payload?.form !== 'batch-orders') return
    sessionStorage.removeItem('ai-pending-prefill')
    batchText.value = action.payload.batchText || ''
  } catch { /* 忽略 */ }
}

async function parseBatch() {
  if (!selectedEncounter.value) return
  batchParsing.value = true
  try {
    batchIntent.value = await parseIntent(selectedEncounter.value.encounterId, batchText.value.trim(), null, stableWriteKey(emptyWriteKey(), 'batch-parse'))
    batchSelected.value = batchIntent.value.actions.map((a) => a.actionId)
    batchEdits.value = initialBatchDraftEdits(batchIntent.value.actions)
    ElMessage.success(`已拆成 ${batchIntent.value.actions.length} 条任务`)
  } catch (e) { ElMessage.error(e instanceof Error ? e.message : '解析失败') } finally { batchParsing.value = false }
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
  } catch (e) { ElMessage.error(e instanceof Error ? e.message : '生成失败') } finally { batchConfirming.value = false }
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
  if (!code) return ''
  return ROUTE_OPTIONS.find((option) => option.value === code)?.label ?? '未知途径'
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

async function createFormal() {
  const gateError = gateReasonError()
  if (gateError) { ElMessage.warning(gateError); return }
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
</script>

<template>
  <AppShell title="住院医嘱">
    <div class="orders">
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
      </section>
      <aside class="orders__ai">
        <h2>一段话批量开医嘱</h2>
        <p>输入一段医嘱文字，系统自动分块成多条任务，规则+AI 解析后逐条勾选确认，生成医嘱草稿。</p>
        <el-input v-model="batchText" type="textarea" :rows="5" placeholder="如：头孢曲松钠静脉滴注 Q8H 5天长期医嘱；口服阿司匹林每日一次长期医嘱；复查血常规临时医嘱" />
        <el-button type="primary" size="small" :loading="batchParsing" :disabled="!selectedEncounter || !batchText.trim()" @click="parseBatch" style="margin-top:8px">解析成任务</el-button>
        <div v-if="batchIntent" style="margin-top:12px">
          <el-checkbox-group v-model="batchSelected">
            <div v-for="a in batchIntent.actions" :key="a.actionId" class="batch-draft-card">
              <el-checkbox :value="a.actionId">{{ a.label }}</el-checkbox>
              <div class="batch-draft-segment">{{ String(a.parameters.segment || a.evidence?.[0] || '') }}</div>
              <div v-if="isOrderDraftAction(a) && batchEdits[a.actionId]" class="batch-draft-edit">
                <el-select
                  v-model="batchEdits[a.actionId].frequencyCode"
                  clearable
                  value-on-clear=""
                  placeholder="选择频次"
                  size="small"
                  style="width: 168px"
                  :disabled="!batchSelected.includes(a.actionId)"
                  aria-label="草稿频次"
                >
                  <el-option
                    v-for="option in FREQUENCY_OPTIONS"
                    :key="option.value"
                    :label="option.label"
                    :value="option.value"
                  />
                </el-select>
                <span class="batch-draft-days">
                  疗程
                  <el-input-number
                    v-model="batchEdits[a.actionId].durationDays"
                    :min="1"
                    :max="30"
                    size="small"
                    style="width: 96px"
                    :disabled="!batchSelected.includes(a.actionId)"
                    aria-label="草稿疗程天数"
                  />
                  天
                </span>
                <span class="batch-draft-price">
                  单价
                  <el-input-number
                    v-model="batchEdits[a.actionId].unitPrice"
                    :min="0"
                    :precision="2"
                    size="small"
                    style="width: 104px"
                    :disabled="!batchSelected.includes(a.actionId)"
                    aria-label="草稿单价"
                  />
                  元{{ batchEdits[a.actionId].unit ? `/${batchEdits[a.actionId].unit}` : '' }}
                  <el-tag v-if="!batchEdits[a.actionId].priceMatched && !(batchEdits[a.actionId].unitPrice > 0)" type="warning" size="small">未匹配价格，请手动填写</el-tag>
                </span>
                <div class="batch-draft-summary">{{ batchDraftSummary(batchEdits[a.actionId]) }}</div>
              </div>
            </div>
          </el-checkbox-group>
          <el-button type="success" size="small" :loading="batchConfirming" :disabled="!batchSelected.length" @click="confirmBatch">确认生成 {{ batchSelected.length }} 条医嘱草稿</el-button>
        </div>
      </aside>
    </div>

    <ServiceRecommendationDrawer
      v-if="canDoctorServiceRecommendation"
      v-model="serviceRecommendOpen"
      :encounter-id="orders.selectedEncounterId.value"
    />

    <el-dialog v-model="createOpen" :title="createDialogTitle" width="640px" align-center>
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
        <el-form-item label="项目类别">
          <el-select v-model="form.items[0].itemType" style="width: 220px">
            <el-option
              v-for="type in ORDER_ITEM_TYPES"
              :key="type"
              :label="ORDER_ITEM_TYPE_LABELS[type]"
              :value="type"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="项目名称">
          <div class="order-name-field">
            <div class="order-name-input-wrap">
              <el-input
                v-model="form.items[0].itemName"
                placeholder="输入项目名称 / 别名 / 编码，如：头孢呋辛、阿司匹林"
                clearable
                role="combobox"
                aria-autocomplete="list"
                aria-label="医嘱项目名称"
                aria-controls="order-item-suggestion-list"
                :aria-expanded="itemSuggestions.length > 0"
                :aria-activedescendant="highlightedSuggestionId"
                @keydown="onItemNameKeydown"
                @focus="onItemNameFocus"
                @blur="onItemNameBlur"
              />
              <ul
                v-if="itemSuggestions.length > 0"
                id="order-item-suggestion-list"
                ref="suggestionListRef"
                class="suggestion-list"
                role="listbox"
                aria-label="医嘱项目候选"
              >
                <li
                  v-for="(item, index) in itemSuggestions"
                  :id="suggestionOptionId(index)"
                  :key="item.itemCode"
                  class="suggestion-item"
                  :class="{ active: index === highlightedSuggestionIndex }"
                  role="option"
                  :aria-selected="index === highlightedSuggestionIndex"
                  @mousedown.prevent="applySuggestion(item)"
                >
                  <span class="suggestion-type">[{{ orderItemTypeLabel(item.itemType) }}]</span>
                  <span class="suggestion-name">{{ item.itemName }}</span>
                  <span class="suggestion-code">{{ item.itemCode }}</span>
                  <span class="suggestion-meta">
                    {{ item.itemType === 'DRUG' ? routeLabel(item.routeCode) : '途径不适用' }} ·
                    {{ frequencyLabel(item.frequencyCode) }}
                  </span>
                </li>
              </ul>
            </div>
            <div class="completion-hint">
              <span>按 <kbd>Tab</kbd> 补全</span>
              <span v-if="itemCompletionPreview" class="completion-preview">
                补全预览：[{{ orderItemTypeLabel(itemCompletionPreview.itemType) }}]
                {{ itemCompletionPreview.itemName }} ·
                {{ itemCompletionPreview.itemCode }} ·
                {{ routePreviewLabel(itemCompletionPreview.routeCode) }} ·
                {{ frequencyLabel(itemCompletionPreview.frequencyCode) }}
              </span>
            </div>
          </div>
        </el-form-item>
        <el-form-item label="项目编码">
          <el-input
            v-model="form.items[0].itemCode"
            placeholder="选择或按 Tab 补全后自动回填，可手工编辑"
          />
        </el-form-item>
        <el-form-item label="途径">
          <div class="route-field">
            <el-select
              v-model="form.items[0].routeCode"
              :disabled="form.items[0].itemType !== 'DRUG'"
              :placeholder="form.items[0].itemType === 'DRUG' ? '选择途径' : '非药品项目不适用'"
              style="width: 220px"
            >
              <el-option
                v-for="option in ROUTE_OPTIONS"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
            <span v-if="form.items[0].itemType !== 'DRUG'" class="muted">
              非药品项目不适用给药途径
            </span>
          </div>
        </el-form-item>
        <el-form-item label="频次">
          <el-select v-model="form.items[0].frequencyCode" placeholder="选择频次" style="width: 220px">
            <el-option
              v-for="option in FREQUENCY_OPTIONS"
              :key="option.value"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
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
        <el-form-item v-if="form.debtBypassFlag" label="欠费绕过理由">
          <el-input
            v-model="form.debtBypassReason"
            type="textarea"
            :rows="2"
            maxlength="200"
            show-word-limit
            placeholder="欠费急抢救绕过理由（主治/主任授权，服务端审计）"
          />
        </el-form-item>
        <el-form-item v-if="form.isVerbal || form.orderType === 'STAT'" label="急诊抢救理由">
          <el-input
            v-model="form.emergencyReason"
            type="textarea"
            :rows="2"
            maxlength="200"
            show-word-limit
            placeholder="急诊抢救/口头医嘱理由（口头医嘱必填，服务端审计）"
          />
        </el-form-item>
      </el-form>
      <div v-if="orders.previewPlans.value.length" class="preview">
        <p>拆分预览 {{ orders.previewPlans.value.length }} 条</p>
        <ul>
          <li v-for="plan in orders.previewPlans.value" :key="`${plan.planDate}-${plan.sequenceNo}`">
            {{ plan.planDate }} {{ fmtDateTime(plan.plannedTime) }} {{ frequencyLabel(plan.cycleCode) }}
          </li>
        </ul>
      </div>
      <template #footer>
        <el-button :loading="orders.saving.value" @click="preview">拆分预览</el-button>
        <el-button type="primary" :loading="orders.saving.value" @click="createFormal">正式开立并提交</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="planOpen" title="执行计划" size="520px">
      <el-alert v-if="!(orders.detail.value?.executionPlans?.length)" title="校对通过后生成执行计划" type="info" :closable="false" show-icon style="margin-bottom:12px" />
      <el-table :data="orders.detail.value?.executionPlans ?? []" row-key="planId">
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

    <el-dialog v-model="skinTestOpen" title="录入皮试结果" width="420px">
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

    <el-dialog v-model="stopOpen" title="停止医嘱" width="420px">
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

.patient-cards {
  margin-bottom: 14px;
  padding: 14px;
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  background: var(--surface);
  box-shadow: var(--shadow-sm);
}

.patient-cards-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 10px;
}

.patient-cards-head h2 {
  margin: 0;
  font-size: 15px;
  color: var(--fg);
}

.patient-cards-count {
  color: var(--muted);
  font-size: 12px;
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

.patient-card-item:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

.patient-card-item.is-selected {
  border-color: var(--accent);
  background: var(--accent-light);
  box-shadow: 0 0 0 2px var(--accent-soft);
}

.patient-card-item--preset {
  max-width: 340px;
  margin-bottom: 10px;
  border-style: dashed;
}

.patient-card-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.patient-card-no {
  color: var(--fg);
  font-family: var(--font-mono);
  font-variant-numeric: tabular-nums;
  font-size: 13px;
  font-weight: 700;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.patient-card-meta {
  color: var(--muted);
  font-size: 12px;
  line-height: 1.4;
}

.patient-card-diagnosis {
  color: var(--fg);
  font-size: 13px;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.patient-card-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-top: 2px;
  font-variant-numeric: tabular-nums;
}

.patient-cards-empty {
  margin: 0;
  padding: 22px 8px;
  color: var(--muted);
  font-size: 13px;
  text-align: center;
}

.muted { color: var(--muted); font-size: 13px; }

.patient-banner {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
  padding: 14px 18px;
  margin-bottom: 16px;
  border-radius: var(--radius-lg);
  background: linear-gradient(90deg, var(--accent-soft), var(--success-soft));
  border: 1px solid var(--border);
  font-variant-numeric: tabular-nums;
}

.groups { display: grid; gap: 20px; }
.group h3 { margin: 0 0 10px; }
.group h3 small { color: var(--muted); font-weight: 400; }

.order-card {
  display: flex;
  align-items: center;
  gap: 16px;
  padding: 14px 18px;
  margin-bottom: 10px;
  border-radius: var(--radius-lg);
  background: var(--surface);
  border: 1px solid var(--border);
  border-left: 4px solid var(--muted);
  font-variant-numeric: tabular-nums;
  transition:
    border-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    box-shadow var(--duration-fast, 140ms) var(--ease-out, ease-out),
    transform var(--duration-fast, 140ms) var(--ease-out, ease-out);
}

.order-card:hover {
  box-shadow: var(--shadow-sm);
}

.order-card:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

.order-card.is-active { border-left-color: var(--success); }
.order-card.is-pending_verify { border-left-color: var(--warning); }
.order-card.is-returned { border-left-color: var(--danger); }
.order-card.is-stopped,
.order-card.is-cancelled,
.order-card.is-completed { opacity: .65; }

.order-main { flex: 1; display: grid; gap: 4px; min-width: 0; }
.order-actions { display: flex; flex-wrap: wrap; gap: 4px; }
.empty { color: var(--muted); text-align: center; padding: 40px 0; }
.reject { color: var(--danger); font-size: 13px; }

.orders__ai {
  padding: 16px;
  border: 1px dashed var(--border);
  border-radius: var(--radius-lg);
  background: var(--surface);
}

.orders__ai h2 {
  margin: 0 0 8px;
  font-size: 16px;
}

.batch-draft-card {
  margin: 8px 0;
  padding: 8px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface-subtle, var(--bg));
  font-variant-numeric: tabular-nums;
}

.batch-draft-segment {
  margin: 2px 0 0 24px;
  color: var(--muted);
  font-size: 12px;
}

.batch-draft-edit {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin: 8px 0 0 24px;
}

.batch-draft-days {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}

.batch-draft-price {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  flex-wrap: wrap;
  font-variant-numeric: tabular-nums;
}

.batch-draft-summary {
  flex: 1 0 100%;
  line-height: 1.6;
  word-break: break-all;
  color: var(--muted);
  font-size: 12px;
}

.preview {
  margin-top: 12px;
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}

.order-name-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  width: 100%;
}

.order-name-input-wrap {
  position: relative;
  width: 100%;
}

.suggestion-list {
  position: absolute;
  top: calc(100% + 4px);
  left: 0;
  right: 0;
  z-index: 3000;
  margin: 0;
  padding: 4px;
  list-style: none;
  max-height: 240px;
  overflow-y: auto;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  box-shadow: var(--shadow-md);
}

.suggestion-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
  border-radius: var(--radius-sm, 6px);
  cursor: pointer;
  line-height: 1.3;
  transition:
    background-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    color var(--duration-fast, 140ms) var(--ease-out, ease-out);
}

.suggestion-item:hover,
.suggestion-item.active {
  background: var(--accent-soft);
  color: var(--accent);
}

.suggestion-item:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: -2px;
  box-shadow: var(--focus-ring);
}

.suggestion-type {
  color: var(--accent);
  font-size: 11px;
  font-weight: 600;
  white-space: nowrap;
}

.suggestion-name {
  font-size: 13px;
  font-weight: 600;
}

.suggestion-code {
  color: var(--muted);
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 11px;
  font-variant-numeric: tabular-nums;
}

.suggestion-meta {
  margin-left: auto;
  color: var(--muted);
  font-size: 11px;
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.completion-hint {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  color: var(--muted);
  font-size: 12px;
}

.completion-hint kbd {
  display: inline-block;
  padding: 0 4px;
  border: 1px solid var(--border);
  border-radius: 4px;
  background: var(--surface);
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 11px;
}

.completion-preview {
  color: var(--accent);
}

.route-field {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.orders :deep(.el-button:focus-visible),
.orders__toolbar :deep(.el-button:focus-visible) {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

@media (max-width: 960px) {
  .orders {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 640px) {
  .patient-card-grid {
    grid-template-columns: 1fr;
  }

  .order-card {
    flex-wrap: wrap;
    align-items: flex-start;
    gap: 10px;
    padding: 12px 14px;
  }

  .order-actions {
    width: 100%;
  }
}

@media (prefers-reduced-motion: reduce) {
  .patient-card-item,
  .order-card,
  .suggestion-item {
    transition: none;
  }

  .patient-card-item:active {
    transform: none;
  }
}
</style>
