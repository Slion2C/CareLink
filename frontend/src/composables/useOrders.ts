import { ref } from 'vue'
import { ApiError } from '../api/client'
import * as encounterApi from '../api/encounters'
import * as orderApi from '../api/orders'
import type { Encounter } from '../api/encounters'
import type { Order, OrderCreateRequest, OrderExecutionPlan } from '../api/orders'
import type { RolePermissionFlags } from './useRolePermissions'
import { emptyWriteKey, resetWriteKey, stableWriteKey, type WriteKeyBag } from '../utils/stableWriteKey'

const CANCELLABLE = ['DRAFT', 'PENDING_VERIFY', 'RETURNED']

export type { Order, OrderCreateRequest, OrderExecutionPlan, Encounter }

export type VerifyFailureKind = 'dependency' | 'conflict' | 'other'

export function classifyVerifyFailure(error: unknown): VerifyFailureKind {
  if (error instanceof ApiError && error.code === 50010) {
    return 'dependency'
  }
  if (error instanceof ApiError && error.code === 50005) {
    return 'conflict'
  }
  return 'other'
}

export function orderActionVisibility(flags: RolePermissionFlags, status: string) {
  return {
    canCreate: flags.canManageOrders,
    canSubmit: flags.canManageOrders && status === 'DRAFT',
    canStop: flags.canManageOrders && status === 'ACTIVE',
    canCancel: flags.canManageOrders && CANCELLABLE.includes(status),
    canVerify: flags.canVerifyOrders && status === 'PENDING_VERIFY',
    canReject: flags.canVerifyOrders && status === 'PENDING_VERIFY',
  }
}

function messageOf(error: unknown): string {
  if (error instanceof ApiError) {
    return error.message
  }
  return error instanceof Error ? error.message : '请求失败'
}

export function useOrders() {
  const encounters = ref<Encounter[]>([])
  const selectedEncounterId = ref('')
  const orders = ref<Order[]>([])
  const detail = ref<Order | null>(null)
  const previewPlans = ref<OrderExecutionPlan[]>([])
  const statusFilter = ref('')
  const typeFilter = ref('')
  const loading = ref(false)
  const saving = ref(false)
  const errorMessage = ref('')
  const lastErrorCode = ref<number | null>(null)
  const createBag: WriteKeyBag = emptyWriteKey()
  const submitBag: WriteKeyBag = emptyWriteKey()
  const verifyBag: WriteKeyBag = emptyWriteKey()
  const rejectBag: WriteKeyBag = emptyWriteKey()
  const stopBag: WriteKeyBag = emptyWriteKey()
  const cancelBag: WriteKeyBag = emptyWriteKey()

  function remember(error: unknown) {
    lastErrorCode.value = error instanceof ApiError ? error.code : null
    errorMessage.value = messageOf(error)
  }

  async function loadEncounters() {
    loading.value = true
    errorMessage.value = ''
    lastErrorCode.value = null
    try {
      const page = await encounterApi.fetchEncounters({ status: 'IN_HOSPITAL', page: 1, size: 50 })
      encounters.value = page.items
    } catch (error) {
      encounters.value = []
      remember(error)
      throw error
    } finally {
      loading.value = false
    }
  }

  async function loadOrders() {
    const encounterId = selectedEncounterId.value
    if (!encounterId) {
      orders.value = []
      return
    }
    loading.value = true
    errorMessage.value = ''
    lastErrorCode.value = null
    try {
      const page = await orderApi.fetchOrders(encounterId, {
        status: statusFilter.value || undefined,
        orderType: typeFilter.value || undefined,
        page: 1,
        size: 50,
      })
      orders.value = page.items
    } catch (error) {
      orders.value = []
      remember(error)
      throw error
    } finally {
      loading.value = false
    }
  }

  async function openOrder(orderId: string) {
    loading.value = true
    errorMessage.value = ''
    try {
      detail.value = await orderApi.fetchOrder(orderId)
      return detail.value
    } catch (error) {
      detail.value = null
      remember(error)
      throw error
    } finally {
      loading.value = false
    }
  }

  async function previewOrder(body: OrderCreateRequest) {
    const encounterId = selectedEncounterId.value
    if (!encounterId) {
      throw new Error('请先选择在院患者')
    }
    saving.value = true
    errorMessage.value = ''
    try {
      const key = stableWriteKey(createBag, { ...body, dryRun: true, encounterId })
      const preview = await orderApi.createOrder(encounterId, { ...body, dryRun: true }, key)
      previewPlans.value = preview.executionPlans ?? []
      return preview
    } catch (error) {
      previewPlans.value = []
      remember(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  async function createOrder(body: OrderCreateRequest) {
    const encounterId = selectedEncounterId.value
    if (!encounterId) {
      throw new Error('请先选择在院患者')
    }
    const payload = { ...body, dryRun: false }
    const key = stableWriteKey(createBag, { ...payload, encounterId })
    saving.value = true
    errorMessage.value = ''
    lastErrorCode.value = null
    try {
      const created = await orderApi.createOrder(encounterId, payload, key)
      resetWriteKey(createBag)
      await loadOrders()
      return created
    } catch (error) {
      remember(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  async function submitOrder(order: Order) {
    return writeOrder(submitBag, { orderId: order.orderId, version: order.version, action: 'submit' }, () =>
      orderApi.submitOrder(order.orderId, order.version, stableWriteKey(submitBag, {
        orderId: order.orderId,
        version: order.version,
        action: 'submit',
      })),
    )
  }

  async function verifyOrder(order: Order) {
    return writeOrder(verifyBag, { orderId: order.orderId, version: order.version, action: 'verify' }, () =>
      orderApi.verifyOrder(order.orderId, order.version, stableWriteKey(verifyBag, {
        orderId: order.orderId,
        version: order.version,
        action: 'verify',
      })),
    )
  }

  async function rejectOrder(order: Order, reason: string) {
    const payload = { orderId: order.orderId, version: order.version, reason, action: 'reject' }
    return writeOrder(rejectBag, payload, () =>
      orderApi.rejectOrder(order.orderId, reason, order.version, stableWriteKey(rejectBag, payload)),
    )
  }

  async function stopOrder(order: Order, reason: string) {
    const payload = { orderId: order.orderId, version: order.version, reason, action: 'stop' }
    return writeOrder(stopBag, payload, () =>
      orderApi.stopOrder(order.orderId, reason, order.version, stableWriteKey(stopBag, payload)),
    )
  }

  async function cancelOrder(order: Order, reason: string) {
    const payload = { orderId: order.orderId, version: order.version, reason, action: 'cancel' }
    return writeOrder(cancelBag, payload, () =>
      orderApi.cancelOrder(order.orderId, reason, order.version, stableWriteKey(cancelBag, payload)),
    )
  }

  async function writeOrder(bag: WriteKeyBag, payload: unknown, action: () => Promise<Order>) {
    stableWriteKey(bag, payload)
    saving.value = true
    errorMessage.value = ''
    lastErrorCode.value = null
    try {
      const saved = await action()
      resetWriteKey(bag)
      await loadOrders()
      return saved
    } catch (error) {
      remember(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  return {
    encounters,
    selectedEncounterId,
    orders,
    detail,
    previewPlans,
    statusFilter,
    typeFilter,
    loading,
    saving,
    errorMessage,
    lastErrorCode,
    loadEncounters,
    loadOrders,
    openOrder,
    previewOrder,
    createOrder,
    submitOrder,
    verifyOrder,
    rejectOrder,
    stopOrder,
    cancelOrder,
  }
}
