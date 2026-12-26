import { getCurrentInstance, onUnmounted, ref } from 'vue'
import { ApiError } from '../api/client'
import * as examApi from '../api/outpatientExam'
import { getActiveClinicalCache } from '../stores/clinicalCache'
import type {
  ExamCancelRequest,
  ExamCatalogItem,
  ExamCatalogQuery,
  ExamCheckInView,
  ExamOrderCreateRequest,
  ExamOrderView,
  ExamSubmitRequest,
} from '../api/outpatientExam'
import { InpatientErrorCode } from '../types/api'
import {
  asyncScopeAllows,
  createAsyncScope,
  disposeAsyncScope,
  nextAsyncToken,
  toErrorMessage,
} from './clinicalAsync'
import { emptyWriteKey, resetWriteKey, stableWriteKey, type WriteKeyBag } from '../utils/stableWriteKey'

function isExamConflict(error: unknown): boolean {
  return error instanceof ApiError
    && (error.code === InpatientErrorCode.STATE_CONFLICT
      || error.code === InpatientErrorCode.VERSION_CONFLICT
      || error.code === 409)
}

export function useOutpatientExam() {
  const currentOrder = ref<ExamOrderView | null>(null)
  const ordersHistory = ref<ExamOrderView[]>([])
  const lastCheckIn = ref<ExamCheckInView | null>(null)
  const loading = ref(false)
  const submitting = ref(false)
  const errorMessage = ref('')
  const catalogItems = ref<ExamCatalogItem[]>([])
  const catalogTotal = ref(0)
  const catalogComplete = ref(false)
  const catalogLoading = ref(false)
  const catalogError = ref('')

  const scope = createAsyncScope()
  const refreshScope = createAsyncScope()
  const catalogScope = createAsyncScope()
  const createBag: WriteKeyBag = emptyWriteKey()
  const submitBag: WriteKeyBag = emptyWriteKey()
  const syncBag: WriteKeyBag = emptyWriteKey()
  const cancelBag: WriteKeyBag = emptyWriteKey()
  const checkInBag: WriteKeyBag = emptyWriteKey()
  let activeOrderId = ''
  let activeRegistrationId = ''
  let writeSeq = 0

  if (getCurrentInstance()) {
    onUnmounted(() => dispose())
  }

  function dispose() {
    disposeAsyncScope(scope)
    disposeAsyncScope(refreshScope)
    disposeAsyncScope(catalogScope)
    loading.value = false
    submitting.value = false
    catalogLoading.value = false
    writeSeq += 1
  }

  function resetContext() {
    nextAsyncToken(scope)
    nextAsyncToken(refreshScope)
    activeOrderId = ''
    activeRegistrationId = ''
    currentOrder.value = null
    ordersHistory.value = []
    lastCheckIn.value = null
    loading.value = false
    submitting.value = false
    errorMessage.value = ''
    catalogTotal.value = 0
    catalogComplete.value = false
    resetWriteKey(createBag)
    resetWriteKey(submitBag)
    resetWriteKey(syncBag)
    resetWriteKey(cancelBag)
    resetWriteKey(checkInBag)
    writeSeq += 1
  }

  function stillCurrent(orderId: string, contextSeq = scope.seq): boolean {
    return asyncScopeAllows(scope, contextSeq, activeOrderId === orderId)
  }

  function rememberOrder(view: ExamOrderView) {
    // 手工按单号加载了其他挂号的检查单时，列表切换到该挂号，避免跨患者混列。
    if (view.registrationId && activeRegistrationId && view.registrationId !== activeRegistrationId) {
      activeRegistrationId = view.registrationId
      ordersHistory.value = [view]
      return
    }
    if (view.registrationId) activeRegistrationId = view.registrationId
    const index = ordersHistory.value.findIndex((item) => item.examOrderId === view.examOrderId)
    if (index >= 0) {
      ordersHistory.value = ordersHistory.value.map((item, idx) => idx === index ? view : item)
    } else {
      ordersHistory.value = [view, ...ordersHistory.value]
    }
  }

  function applyOrder(view: ExamOrderView) {
    currentOrder.value = view
    rememberOrder(view)
  }

  async function refreshOrderAfterConflict(orderId: string, contextSeq: number): Promise<void> {
    if (!stillCurrent(orderId, contextSeq)) {
      return
    }
    const token = nextAsyncToken(refreshScope)
    try {
      const latest = await examApi.getExamOrder(orderId)
      if (asyncScopeAllows(refreshScope, token, stillCurrent(orderId, contextSeq))) {
        applyOrder(latest)
      }
    } catch {
      // 冲突刷新失败时保留原错误提示，等待用户手动重试。
    }
  }

  async function handleWriteConflict(
    error: unknown,
    orderId: string,
    message: string,
    contextSeq: number,
  ): Promise<never> {
    if (isExamConflict(error) && stillCurrent(orderId, contextSeq)) {
      errorMessage.value = message
      await refreshOrderAfterConflict(orderId, contextSeq)
      if (stillCurrent(orderId, contextSeq)) {
        errorMessage.value = message
      }
    } else if (stillCurrent(orderId, contextSeq)) {
      errorMessage.value = message
    }
    throw error
  }

  async function createOrder(
    registrationId: string,
    body: ExamOrderCreateRequest,
  ): Promise<ExamOrderView> {
    const regId = registrationId.trim()
    activeRegistrationId = regId
    const writeId = ++writeSeq
    const token = nextAsyncToken(scope)
    const key = stableWriteKey(createBag, { action: 'createOrder', registrationId: regId, body })
    submitting.value = true
    errorMessage.value = ''
    try {
      const created = await examApi.createExamOrder(regId, body, key)
      resetWriteKey(createBag)
      if (asyncScopeAllows(scope, token, true)) {
        activeOrderId = created.examOrderId
        applyOrder(created)
      }
      return created
    } catch (error) {
      if (asyncScopeAllows(scope, token, true)) {
        errorMessage.value = toErrorMessage(error, '检查申请创建失败')
      }
      throw error
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  async function submitOrder(
    examOrderId: string,
    body: ExamSubmitRequest,
  ): Promise<ExamOrderView> {
    const orderId = examOrderId.trim()
    const contextSeq = scope.seq
    activeOrderId = orderId
    const writeId = ++writeSeq
    const key = stableWriteKey(submitBag, { action: 'submitOrder', examOrderId: orderId, body })
    submitting.value = true
    errorMessage.value = ''
    try {
      const view = await examApi.submitExamOrder(orderId, body, key)
      resetWriteKey(submitBag)
      if (stillCurrent(orderId, contextSeq)) {
        applyOrder(view)
      }
      return view
    } catch (error) {
      return handleWriteConflict(error, orderId, toErrorMessage(error, '检查申请提交失败'), contextSeq)
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  async function syncPayment(examOrderId: string): Promise<ExamOrderView> {
    const orderId = examOrderId.trim()
    const contextSeq = scope.seq
    activeOrderId = orderId
    const writeId = ++writeSeq
    const key = stableWriteKey(syncBag, { action: 'syncPayment', examOrderId: orderId })
    submitting.value = true
    errorMessage.value = ''
    try {
      const view = await examApi.syncExamPayment(orderId, key)
      resetWriteKey(syncBag)
      if (stillCurrent(orderId, contextSeq)) {
        applyOrder(view)
      }
      return view
    } catch (error) {
      // 50010 外部依赖失败绝不伪造 PAID；仅保留错误提示供原键重试。
      return handleWriteConflict(
        error,
        orderId,
        toErrorMessage(error, '缴费核验失败，请稍后重试'),
        contextSeq,
      )
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  /**
   * 按挂号从后端恢复检查单列表（刷新/重登/切换患者后）：列表与当前单都以服务端为准，
   * 自动选中最新一张未撤销单，使缴费核验/分项签到入口立即可用。
   */
  async function loadByRegistration(registrationId: string): Promise<ExamOrderView[] | null> {
    const regId = registrationId.trim()
    if (!regId) {
      ordersHistory.value = []
      currentOrder.value = null
      activeOrderId = ''
      activeRegistrationId = ''
      return []
    }
    if (activeRegistrationId && activeRegistrationId !== regId) {
      resetContext()
    }
    activeRegistrationId = regId
    const token = nextAsyncToken(scope)
    loading.value = true
    errorMessage.value = ''
    try {
      const rows = await examApi.listExamOrdersByRegistration(regId)
      if (!asyncScopeAllows(scope, token, activeRegistrationId === regId)) {
        return null
      }
      const list = (Array.isArray(rows) ? rows : [])
        .filter((row) => !row.registrationId || row.registrationId === regId)
      ordersHistory.value = list
      const keep = currentOrder.value
        ? list.find((row) => row.examOrderId === currentOrder.value?.examOrderId)
        : undefined
      const selected = keep ?? list.find((row) => row.cancelState !== 'CANCELLED') ?? list[0] ?? null
      currentOrder.value = selected
      activeOrderId = selected?.examOrderId ?? ''
      return list
    } catch (error) {
      if (asyncScopeAllows(scope, token, activeRegistrationId === regId)) {
        ordersHistory.value = []
        currentOrder.value = null
        activeOrderId = ''
        errorMessage.value = toErrorMessage(error, '检查单列表加载失败')
      }
      throw error
    } finally {
      if (asyncScopeAllows(scope, token, activeRegistrationId === regId)) {
        loading.value = false
      }
    }
  }

  async function loadOrder(examOrderId: string): Promise<ExamOrderView | null> {
    const orderId = examOrderId.trim()
    activeOrderId = orderId
    const token = nextAsyncToken(scope)
    loading.value = true
    errorMessage.value = ''
    try {
      const view = await examApi.getExamOrder(orderId)
      if (!asyncScopeAllows(scope, token, activeOrderId === orderId)) {
        return null
      }
      applyOrder(view)
      return view
    } catch (error) {
      if (asyncScopeAllows(scope, token, activeOrderId === orderId)) {
        currentOrder.value = null
        errorMessage.value = toErrorMessage(error, '检查申请加载失败')
      }
      throw error
    } finally {
      if (asyncScopeAllows(scope, token, activeOrderId === orderId)) {
        loading.value = false
      }
    }
  }

  async function cancelOrder(
    examOrderId: string,
    body: ExamCancelRequest,
  ): Promise<ExamOrderView> {
    const orderId = examOrderId.trim()
    const contextSeq = scope.seq
    activeOrderId = orderId
    const writeId = ++writeSeq
    const key = stableWriteKey(cancelBag, { action: 'cancelOrder', examOrderId: orderId, body })
    submitting.value = true
    errorMessage.value = ''
    try {
      const view = await examApi.cancelExamOrder(orderId, body, key)
      resetWriteKey(cancelBag)
      if (stillCurrent(orderId, contextSeq)) {
        applyOrder(view)
      }
      return view
    } catch (error) {
      return handleWriteConflict(error, orderId, toErrorMessage(error, '撤销检查申请失败'), contextSeq)
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  async function checkInRequest(examRequestId: string): Promise<ExamCheckInView> {
    const requestId = examRequestId.trim()
    const contextOrderId = activeOrderId
    const contextSeq = scope.seq
    const writeId = ++writeSeq
    const key = stableWriteKey(checkInBag, {
      action: 'checkInRequest',
      examRequestId: requestId,
      examOrderId: contextOrderId,
    })
    submitting.value = true
    errorMessage.value = ''
    try {
      const view = await examApi.checkInExamRequest(requestId, key)
      resetWriteKey(checkInBag)
      if (stillCurrent(contextOrderId, contextSeq)) {
        lastCheckIn.value = view
        if (currentOrder.value) {
          currentOrder.value = {
            ...currentOrder.value,
            items: currentOrder.value.items.map((item) =>
              item.examRequestId === view.examRequestId
                ? { ...item, checkInStatus: view.checkInStatus, examState: view.examState }
                : item),
          }
          rememberOrder(currentOrder.value)
        }
      }
      return view
    } catch (error) {
      const message = toErrorMessage(error, '检查分项签到失败')
      if (isExamConflict(error)
        && contextOrderId
        && stillCurrent(contextOrderId, contextSeq)) {
        errorMessage.value = message
        await refreshOrderAfterConflict(contextOrderId, contextSeq)
        if (stillCurrent(contextOrderId, contextSeq)) {
          errorMessage.value = message
        }
      } else if (stillCurrent(contextOrderId, contextSeq)) {
        errorMessage.value = message
      }
      throw error
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  async function loadCatalog(query?: ExamCatalogQuery, options?: { force?: boolean }): Promise<void> {
    const token = nextAsyncToken(catalogScope)
    catalogLoading.value = true
    catalogError.value = ''
    catalogComplete.value = false
    try {
      const cache = getActiveClinicalCache()
      const page = cache
        ? await cache.getExamCatalogPage(query, { force: options?.force ?? true })
        : await examApi.fetchExamCatalog(query ?? {})
      if (asyncScopeAllows(catalogScope, token, true)) {
        const items = Array.isArray(page?.items) ? page.items : []
        const total = typeof page?.total === 'number' ? page.total : items.length
        const hasFilter = Boolean(query?.techType?.trim() || query?.keyword?.trim())
        catalogItems.value = items
        catalogTotal.value = total
        catalogComplete.value = !hasFilter && items.length >= total
      }
    } catch (error) {
      if (asyncScopeAllows(catalogScope, token, true)) {
        catalogComplete.value = false
        catalogError.value = toErrorMessage(error, '检查项目目录加载失败')
      }
    } finally {
      if (asyncScopeAllows(catalogScope, token, true)) {
        catalogLoading.value = false
      }
    }
  }

  return {
    currentOrder,
    ordersHistory,
    lastCheckIn,
    loading,
    submitting,
    errorMessage,
    catalogItems,
    catalogTotal,
    catalogComplete,
    catalogLoading,
    catalogError,
    createOrder,
    submitOrder,
    syncPayment,
    loadOrder,
    loadByRegistration,
    cancelOrder,
    checkInRequest,
    loadCatalog,
    resetContext,
    dispose,
  }
}

export type OutpatientExamStation = ReturnType<typeof useOutpatientExam>
