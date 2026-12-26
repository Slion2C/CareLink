import { apiGet, apiPost } from './client'
import type { PageResult } from './paging'

export interface OrderItemInput {
  itemType: string
  itemCode: string
  itemName: string
  quantity: number
  unit: string
  unitPrice: number
  dosage?: string
  frequencyCode?: string
  routeCode?: string
  durationDays?: number
  highRisk?: boolean
  skinTestRequired?: boolean
}

export interface OrderCreateRequest {
  orderType: string
  startTime: string
  items: OrderItemInput[]
  source?: string
  relatedIntentId?: string
  debtBypassFlag?: boolean
  isVerbal?: boolean
  dryRun?: boolean
  /** 欠费绕过理由（服务端门禁必填并审计）。 */
  debtBypassReason?: string
  /** 急诊抢救/口头医嘱理由（服务端门禁必填并审计）。 */
  emergencyReason?: string
}

export interface OrderItem {
  itemId: string
  itemType: string
  itemCode: string
  itemName: string
  quantity: number
  unit: string
  unitPrice: number
  amount?: number | null
  dosage?: string | null
  frequencyCode?: string | null
  routeCode?: string | null
  durationDays?: number | null
  highRisk?: boolean | null
  skinTestRequired?: boolean | null
  skinTestResult?: string | null
  status?: string | null
}

export interface OrderExecutionPlan {
  planId: string
  orderId: string
  orderItemId: string
  planDate?: string | null
  plannedTime?: string | null
  sequenceNo?: number | null
  cycleCode?: string | null
  plannedQuantity?: number | null
  status: string
  taskId?: string | null
}

export interface Order {
  orderId: string
  orderNo?: string | null
  encounterId: string
  doctorId?: string | null
  orderType: string
  status: string
  source?: string | null
  relatedIntentId?: string | null
  debtBypassFlag?: boolean | null
  isVerbal?: boolean | null
  startTime?: string | null
  createdAt?: string | null
  stopTime?: string | null
  stopReason?: string | null
  verifiedBy?: string | null
  verifiedAt?: string | null
  rejectedBy?: string | null
  rejectedAt?: string | null
  rejectReason?: string | null
  items: OrderItem[]
  executionPlans: OrderExecutionPlan[]
  doctorName?: string | null
  verifiedByName?: string | null
  rejectedByName?: string | null
  executionPlanCount?: number | null
  taskCount?: number | null
  version: number
}

export interface OrderListQuery {
  status?: string
  orderType?: string
  page?: number
  size?: number
}

export function createOrder(encounterId: string, body: OrderCreateRequest, idempotencyKey: string): Promise<Order> {
  return apiPost<Order>(`/encounters/${encounterId}/orders`, body, idempotencyKey)
}

export function fetchOrders(encounterId: string, query: OrderListQuery): Promise<PageResult<Order>> {
  return apiGet<PageResult<Order>>(`/encounters/${encounterId}/orders`, { params: query })
}

export function fetchOrder(orderId: string): Promise<Order> {
  return apiGet<Order>(`/orders/${orderId}`)
}

export function submitOrder(orderId: string, version: number, idempotencyKey: string, comment?: string): Promise<Order> {
  return apiPost<Order>(
    `/orders/${orderId}/submit`,
    comment && comment.trim() ? { version, comment } : { version },
    idempotencyKey,
  )
}

export function verifyOrder(
  orderId: string,
  version: number,
  idempotencyKey: string,
  comment?: string,
): Promise<Order> {
  // comment 为过敏交叉警告（中/轻度）的确认理由；重度硬拦截传了也不放行。
  return apiPost<Order>(`/orders/${orderId}/verify`, { version, comment }, idempotencyKey)
}

export function recordSkinTest(
  orderId: string,
  itemId: string,
  result: 'NEGATIVE' | 'POSITIVE',
  idempotencyKey: string,
): Promise<Order> {
  return apiPost<Order>(`/orders/${orderId}/items/${itemId}/skin-test`, { result }, idempotencyKey)
}

export function rejectOrder(orderId: string, reason: string, version: number, idempotencyKey: string): Promise<Order> {
  return apiPost<Order>(`/orders/${orderId}/reject`, { reason, version }, idempotencyKey)
}

export function stopOrder(
  orderId: string,
  reason: string,
  version: number,
  idempotencyKey: string,
  effectiveTime?: string,
): Promise<Order> {
  return apiPost<Order>(`/orders/${orderId}/stop`, { reason, version, effectiveTime }, idempotencyKey)
}

export function cancelOrder(orderId: string, reason: string, version: number, idempotencyKey: string): Promise<Order> {
  return apiPost<Order>(`/orders/${orderId}/cancel`, { reason, version }, idempotencyKey)
}
