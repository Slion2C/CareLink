import { computed, reactive, ref, watch } from 'vue'
import { labelOf } from '@/utils/labels'
import { toUserErrorMessage } from '@/utils/userErrorMessage'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ApiError } from '@/api/client'
import type { ExamCatalogItem, ExamItemCreate, ExamRequestView } from '@/api/outpatientExam'
import { InpatientErrorCode } from '@/types/api'
import { useRolePermissions } from '@/composables/useRolePermissions'
import {
  createPayerUserIdState,
} from './outpatientPanelHelpers'
import type { OutpatientExamPanelProps } from './outpatientExamPanelContext'
import { getPayerAccount } from '@/api/outpatientCall'

export function useOutpatientExamPanel(props: OutpatientExamPanelProps) {
  const { canAccessOutpatientStation, canCheckInOutpatientOrder } = useRolePermissions()
  const loadOrderId = ref('')
  const payerState = reactive(createPayerUserIdState(''))
  const cancelReason = ref('')
  const currentOrder = computed(() => props.station.currentOrder.value)
  const activeOrderId = computed(() => currentOrder.value?.examOrderId ?? loadOrderId.value.trim())
  const resultDialogOpen = ref(false)
  const activeExamItemId = ref('')
  const activeExamItem = computed<ExamRequestView | null>(() => {
    if (!activeExamItemId.value || !currentOrder.value) {
      return null
    }
    return currentOrder.value.items.find((item) => item.examRequestId === activeExamItemId.value) ?? null
  })

  function openResultDetail(item: ExamRequestView) {
    activeExamItemId.value = item.examRequestId
    resultDialogOpen.value = true
  }

  function onPayerInput(value: string) {
    payerState.payerUserId = value
    payerState.manuallyEdited = true
  }

  // 付款账号自动填入：选中患者/挂号后按患者解析（余组账号或历史付款账号），
  // 查不到留空手填；医生手改后不再覆盖，换患者重新解析。
  let payerSeq = 0
  async function autofillPayer() {
    const regId = props.registrationId.trim()
    const pid = props.patientId.trim()
    const seq = ++payerSeq
    if (!regId || !pid) return
    try {
      const account = await getPayerAccount(regId, pid)
      if (seq !== payerSeq || payerState.manuallyEdited) return
      if (props.registrationId.trim() !== regId || props.patientId.trim() !== pid) return
      if (account.payerUserId) payerState.payerUserId = account.payerUserId
    } catch {
      // 解析失败不阻断开单，保留手填。
    }
  }

  watch(() => [props.patientId, props.registrationId], () => {
    payerState.payerUserId = ''
    payerState.manuallyEdited = false
    void autofillPayer()
  }, { flush: 'sync', immediate: true })

  function validatePayerUserId(): string | null {
    const payerUserId = payerState.payerUserId.trim()
    if (!payerUserId) return '请填写付款账号（患者登录账号，不是患者编号）'
    if (!/^\d+$/.test(payerUserId)) return '付款账号必须是数字账号'
    if (payerUserId === props.patientId.trim()) return '付款账号不能填患者编号，请填患者登录账号'
    return null
  }

  const createForm = reactive({
    clinicalDiagnosis: '',
    items: [] as ExamItemCreate[],
  })

  const catalogType = ref('')
  const catalogKeyword = ref('')
  const submitBlockMessage = ref('')

  function resetDraftForm() {
    createForm.clinicalDiagnosis = ''
    createForm.items = []
    submitBlockMessage.value = ''
  }

  const catalogById = computed(() => new Map(
    props.station.catalogItems.value.map((item) => [item.medicalTechnologyId, item]),
  ))

  function isUnavailableMedicalTechId(id: string): boolean {
    const code = id.trim()
    if (!code) {
      return false
    }
    if (!catalogById.value.has(code)) {
      return props.station.catalogComplete.value && props.station.catalogItems.value.length > 0
    }
    const catalog = catalogById.value.get(code)
    return catalog?.enabled === false || catalog?.orderable === false
  }

  const filteredCatalogItems = computed(() => {
    const type = catalogType.value
    const keyword = catalogKeyword.value.trim().toLowerCase()
    return props.station.catalogItems.value.filter((item) => {
      if (type && item.techType !== type) {
        return false
      }
      if (!keyword) {
        return true
      }
      return item.techName.toLowerCase().includes(keyword)
        || item.medicalTechnologyId.toLowerCase().includes(keyword)
    })
  })

  const unavailableCatalogIds = computed(() => {
    const ids = new Set(
      props.station.catalogItems.value
        .filter((item) => item.enabled === false || item.orderable === false)
        .map((item) => item.medicalTechnologyId),
    )
    if (props.station.catalogComplete.value && props.station.catalogItems.value.length > 0) {
      for (const row of createForm.items) {
        const code = row.medicalTechnologyId.trim()
        if (code && !catalogById.value.has(code)) {
          ids.add(code)
        }
      }
    }
    return ids
  })

  const hasUnavailableDetails = computed(() =>
    createForm.items.some((row) => isUnavailableMedicalTechId(row.medicalTechnologyId)),
  )

  function isCatalogSelected(item: ExamCatalogItem) {
    return createForm.items.some((row) => row.medicalTechnologyId === item.medicalTechnologyId)
  }

  function toggleCatalogItem(item: ExamCatalogItem) {
    if (!item.orderable || item.enabled === false) {
      return
    }
    const index = createForm.items.findIndex((row) => row.medicalTechnologyId === item.medicalTechnologyId)
    if (index >= 0) {
      createForm.items.splice(index, 1)
      return
    }
    createForm.items.push({
      medicalTechnologyId: item.medicalTechnologyId,
      examType: item.techType,
      requestInfo: item.techType === 'CHECK' ? '常规检查' : '常规检验',
      quantity: 1,
    })
  }

  function onCatalogItemChange(item: ExamItemCreate) {
    const catalog = props.station.catalogItems.value
      .find((row) => row.medicalTechnologyId === item.medicalTechnologyId)
    if (catalog) item.examType = catalog.techType
  }

  function catalogItemName(id: string) {
    return props.station.catalogItems.value
      .find((item) => item.medicalTechnologyId === id)?.techName ?? '自定义项目'
  }

  function removeUnavailableItems() {
    for (let i = createForm.items.length - 1; i >= 0; i -= 1) {
      if (isUnavailableMedicalTechId(createForm.items[i].medicalTechnologyId)) {
        createForm.items.splice(i, 1)
      }
    }
    submitBlockMessage.value = ''
  }

  function removeItem(index: number) {
    createForm.items.splice(index, 1)
  }

  async function createOrder() {
    if (!canAccessOutpatientStation.value) {
      return
    }
    if (!props.registrationId.trim()) {
      ElMessage.warning('请先填写当前挂号单号')
      return
    }
    if (createForm.items.length === 0) {
      ElMessage.warning('请至少添加一个检查检验项目')
      return
    }
    const incompleteRow = createForm.items.find((row) =>
      !row.medicalTechnologyId.trim() || !row.requestInfo.trim())
    if (incompleteRow) {
      ElMessage.warning('请完善每条检查检验明细的项目与检查目的')
      return
    }
    submitBlockMessage.value = ''
    const blockedRows = createForm.items.filter((row) =>
      isUnavailableMedicalTechId(row.medicalTechnologyId))
    if (blockedRows.length > 0) {
      const blockedNames = blockedRows
        .map((row) => `${catalogItemName(row.medicalTechnologyId)}(${row.medicalTechnologyId})`)
        .join('、')
      const message = `明细包含当前不可开项目：${blockedNames}，请先移除不可开明细`
      submitBlockMessage.value = message
      ElMessage.warning(message)
      return
    }
    const payerError = validatePayerUserId()
    if (payerError) { submitBlockMessage.value = payerError; ElMessage.warning(payerError); return }
    try {
      const created = await props.station.createOrder(props.registrationId.trim(), {
        clinicalDiagnosis: createForm.clinicalDiagnosis.trim() || null,
        items: createForm.items.map((item) => ({
          medicalTechnologyId: item.medicalTechnologyId.trim(),
          examType: item.examType,
          requestInfo: item.requestInfo.trim(),
          quantity: Number(item.quantity ?? 1),
        })),
      })
      loadOrderId.value = created.examOrderId
      // 医生确认开单后系统自动生成待缴费单，缴费由患者完成，医生不参与缴费动作。
      await props.station.submitOrder(created.examOrderId, {
        version: created.version,
        payerUserId: payerState.payerUserId.trim(),
      })
      ElMessage.success('检查申请已确认，待患者缴费')
    } catch (error) {
      const fallback = props.station.errorMessage.value || '检查申请创建失败'
      const message = toUserErrorMessage(error, fallback)
      submitBlockMessage.value = message
      ElMessage.error(message)
      if (error instanceof ApiError
        && (error.code === InpatientErrorCode.STATE_CONFLICT
          || error.code === InpatientErrorCode.INVALID_PARAMETER)) {
        await props.station.loadCatalog({ enabled: true, page: 1, size: 50 })
      }
    }
  }

  async function doLoadOrder(orderId = loadOrderId.value, notify = false) {
    const id = orderId.trim()
    if (!id) {
      ElMessage.warning('请填写检查申请单号')
      return null
    }
    loadOrderId.value = id
    try {
      const loaded = await props.station.loadOrder(id)
      if (notify && loaded) {
        ElMessage.success(`已加载检查单 ${loaded.examOrderNo}`)
      }
      return loaded
    } catch {
      ElMessage.error(props.station.errorMessage.value || '检查申请加载失败')
      return null
    }
  }

  async function submitPayment() {
    if (!canAccessOutpatientStation.value || !activeOrderId.value) {
      return
    }
    const version = currentOrder.value?.version ?? 0
    const payerError = validatePayerUserId()
    if (payerError) { ElMessage.warning(payerError); return }
    const payerUserId = payerState.payerUserId.trim()

    try {
      await props.station.submitOrder(activeOrderId.value, {
        version,
        payerUserId,
      })
      ElMessage.success('已提交缴费单')
    } catch {
      ElMessage.error(props.station.errorMessage.value || '提交缴费失败')
    }
  }

  async function syncPayment() {
    if (!canAccessOutpatientStation.value || !activeOrderId.value || props.station.submitting.value) {
      return
    }
    try {
      const view = await props.station.syncPayment(activeOrderId.value)
      if (view.payStatus === 'PAID') {
        ElMessage.success('缴费核验完成：已缴费，患者前往医技科签到后可在此查看签到状态与结果')
      } else {
        ElMessage.warning(`缴费核验完成：当前${labelOf(view.payStatus)}，患者缴费后可再次核验`)
      }
    } catch {
      ElMessage.error(props.station.errorMessage.value || '缴费核验失败')
    }
  }

  const canSyncPayment = computed(() =>
    canAccessOutpatientStation.value
    && Boolean(activeOrderId.value)
    && Boolean(currentOrder.value?.payOrderNo)
    && currentOrder.value?.payStatus !== 'PAID'
    && currentOrder.value?.cancelState !== 'CANCELLED'
    && !props.station.submitting.value)

  async function cancelOrder() {
    if (!canAccessOutpatientStation.value || !activeOrderId.value) {
      return
    }
    if (!cancelReason.value.trim()) {
      ElMessage.warning('请填写撤销原因，如项目开错')
      return
    }
    const paid = currentOrder.value?.payStatus === 'PAID'
    try {
      await ElMessageBox.confirm(
        paid ? '患者已缴费，撤单将同步发起退费，确认撤销？' : '确认撤销这张检查申请？撤销后需重新开单。',
        '撤单确认',
        { confirmButtonText: '确认撤单', cancelButtonText: '返回', type: 'warning' },
      )
    } catch {
      return
    }
    const version = currentOrder.value?.version ?? 0
    try {
      await props.station.cancelOrder(activeOrderId.value, {
        version,
        reason: cancelReason.value.trim() || null,
      })
      ElMessage.success('检查申请已撤销')
    } catch {
      ElMessage.error(props.station.errorMessage.value || '撤销申请失败')
    }
  }

  async function doCheckIn(examRequestId: string) {
    if (!canCheckInOutpatientOrder.value || currentOrder.value?.payStatus !== 'PAID') {
      return
    }
    try {
      const view = await props.station.checkInRequest(examRequestId)
      ElMessage.success(`检查分项已签到（${labelOf(view.checkInStatus)}）`)
    } catch {
      ElMessage.error(props.station.errorMessage.value || '分项签到失败')
    }
  }

  return {
    canAccessOutpatientStation,
    canCheckInOutpatientOrder,
    loadOrderId,
    payerState,
    cancelReason,
    currentOrder,
    activeOrderId,
    resultDialogOpen,
    activeExamItem,
    openResultDetail,
    onPayerInput,
    createForm,
    catalogType,
    catalogKeyword,
    submitBlockMessage,
    resetDraftForm,
    catalogById,
    filteredCatalogItems,
    unavailableCatalogIds,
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
    doCheckIn,
  }
}
