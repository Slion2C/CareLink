import type { Order } from '../../api/orders'

/**
 * 医嘱队列优先级，与后端 OrderQueryService.list 的数据库排序保持一致：
 * 待护士校对最优先，其次待医生处理（已驳回）、执行中；
 * 草稿与已完成/已停止/已取消沉底。同状态内 STAT 优先于长期、备用，
 * 再按开立时间（createdAt，与卡片「开立」显示及后端排序一致）倒序；
 * 旧响应缺 createdAt 时回退生效时间 startTime。前端再排一次是防御：
 * 即使接口返回顺序变化，分组展示也不会把待校对 STAT 压到长期医嘱之后。
 */
const STATUS_RANK: Record<string, number> = {
  PENDING_VERIFY: 0,
  RETURNED: 1,
  ACTIVE: 2,
  DRAFT: 3,
  COMPLETED: 4,
  STOPPED: 5,
  CANCELLED: 6,
}

const TYPE_RANK: Record<string, number> = {
  STAT: 0,
  LONG: 1,
  PRN: 2,
}

export function orderStatusRank(status: string): number {
  return STATUS_RANK[status] ?? 7
}

export function orderTypeRank(orderType: string): number {
  return TYPE_RANK[orderType] ?? 3
}

function timeValue(order: Order): number {
  const raw = order.createdAt || order.startTime
  const parsed = raw ? Date.parse(raw) : Number.NaN
  return Number.isNaN(parsed) ? 0 : parsed
}

export function compareOrders(left: Order, right: Order): number {
  const byStatus = orderStatusRank(left.status) - orderStatusRank(right.status)
  if (byStatus !== 0) return byStatus
  const byType = orderTypeRank(left.orderType) - orderTypeRank(right.orderType)
  if (byType !== 0) return byType
  const byTime = timeValue(right) - timeValue(left)
  if (byTime !== 0) return byTime
  // 编号为数字字符串，按数值倒序与后端 id 倒序一致；非数字时退回字符串比较。
  const leftId = Number(left.orderId)
  const rightId = Number(right.orderId)
  if (Number.isFinite(leftId) && Number.isFinite(rightId) && leftId !== rightId) {
    return rightId - leftId
  }
  return String(right.orderId).localeCompare(String(left.orderId))
}

export function sortOrders(orders: readonly Order[]): Order[] {
  return [...orders].sort(compareOrders)
}

export interface OrderTypeGroup {
  type: string
  label: string
  items: Order[]
}

const TYPE_LABELS: Record<string, string> = {
  LONG: '长期医嘱',
  STAT: '临时医嘱',
  PRN: '备用医嘱',
}

/**
 * 按类型分组，但组间顺序由组内最高优先级医嘱决定、组内按队列优先级排序：
 * 含待校对 STAT 的临时组排在全部长期组之前；只有已取消/草稿的组沉底。
 */
export function groupOrdersByType(orders: readonly Order[]): OrderTypeGroup[] {
  const byType = new Map<string, Order[]>()
  for (const order of orders) {
    const items = byType.get(order.orderType) ?? []
    items.push(order)
    byType.set(order.orderType, items)
  }
  return [...byType.entries()]
    .map(([type, items]) => ({
      type,
      label: TYPE_LABELS[type] ?? '其他医嘱',
      items: sortOrders(items),
    }))
    .sort((left, right) => compareOrders(left.items[0], right.items[0]))
}
