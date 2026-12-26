import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import type { Order } from '../api/orders'
import * as orderApi from '../api/orders'
import * as dischargeApi from '../api/discharge'
import * as emrApi from '../api/emr'
import { groupOrdersByType, sortOrders } from '../components/orders/orderQueue'
import { ORDER_MAX_PAGES, useOrders } from '../composables/useOrders'
import { useDischarge } from '../composables/useDischarge'
import { useAuthStore } from '../stores/auth'

function order(orderId: string, orderType: string, status: string, startTime = '2026-12-25T01:00:00Z'): Order {
  return {
    orderId,
    encounterId: 'enc-1',
    orderType,
    status,
    startTime,
    items: [],
    executionPlans: [],
    version: 0,
  }
}

describe('医嘱队列排序与分组', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  it('待校对 STAT 排最前，已取消/草稿沉底', () => {
    const sorted = sortOrders([
      order('1', 'LONG', 'CANCELLED', '2026-12-25T09:00:00Z'),
      order('2', 'LONG', 'DRAFT', '2026-12-25T08:00:00Z'),
      order('3', 'LONG', 'ACTIVE', '2026-12-25T07:00:00Z'),
      order('4', 'LONG', 'PENDING_VERIFY', '2026-12-25T06:00:00Z'),
      order('5', 'STAT', 'PENDING_VERIFY', '2026-12-25T01:00:00Z'),
      order('6', 'STAT', 'CANCELLED', '2026-12-25T10:00:00Z'),
      order('7', 'PRN', 'PENDING_VERIFY', '2026-12-25T05:00:00Z'),
      order('8', 'LONG', 'RETURNED', '2026-12-25T04:00:00Z'),
    ])
    expect(sorted.map((row) => row.orderId)).toEqual(['5', '4', '7', '8', '3', '2', '6', '1'])
  })

  it('同状态同类型按开立时间倒序', () => {
    const sorted = sortOrders([
      order('1', 'STAT', 'PENDING_VERIFY', '2026-12-25T01:00:00Z'),
      order('2', 'STAT', 'PENDING_VERIFY', '2026-12-25T03:00:00Z'),
    ])
    expect(sorted.map((row) => row.orderId)).toEqual(['2', '1'])
  })

  it('分组后含待校对 STAT 的临时组在长期组之前，组内待校对优先', () => {
    const groups = groupOrdersByType([
      order('1', 'LONG', 'CANCELLED'),
      order('2', 'LONG', 'DRAFT'),
      order('3', 'LONG', 'ACTIVE'),
      order('4', 'LONG', 'PENDING_VERIFY'),
      order('5', 'STAT', 'PENDING_VERIFY'),
      order('6', 'PRN', 'CANCELLED'),
    ])
    expect(groups.map((group) => group.type)).toEqual(['STAT', 'LONG', 'PRN'])
    expect(groups[1].items.map((row) => row.orderId)).toEqual(['4', '3', '2', '1'])
  })

  it('只有已取消医嘱的组沉到含待处理医嘱的组之后', () => {
    const groups = groupOrdersByType([
      order('1', 'STAT', 'CANCELLED'),
      order('2', 'LONG', 'PENDING_VERIFY'),
    ])
    expect(groups.map((group) => group.type)).toEqual(['LONG', 'STAT'])
  })
})

describe('医嘱列表分页拉全', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  it('超 50 条逐页拉全，最早的长期医嘱不被截断', async () => {
    const total = 230
    const fetchSpy = vi.spyOn(orderApi, 'fetchOrders').mockImplementation(async (_encounterId, query) => {
      const pageNo = query.page ?? 1
      const size = query.size ?? 100
      const start = (pageNo - 1) * size
      const items = Array.from(
        { length: Math.max(0, Math.min(size, total - start)) },
        (_, index) => order(String(start + index + 1), 'LONG', 'ACTIVE'),
      )
      return { items, page: pageNo, size, total, pages: Math.ceil(total / size) }
    })
    const state = useOrders()
    state.selectedEncounterId.value = 'enc-1'
    await state.loadOrders()
    expect(fetchSpy.mock.calls.map((call) => call[1].page)).toEqual([1, 2, 3])
    expect(fetchSpy.mock.calls.every((call) => call[1].size === 100)).toBe(true)
    expect(state.orders.value).toHaveLength(total)
    expect(state.orders.value.at(-1)?.orderId).toBe('230')
    expect(state.ordersTotal.value).toBe(total)
    expect(state.ordersTruncated.value).toBe(false)
  })

  it('触及安全上限时标记截断（后端排序保证待处理在前）', async () => {
    vi.spyOn(orderApi, 'fetchOrders').mockImplementation(async (_encounterId, query) => ({
      items: Array.from({ length: 100 }, (_, index) => order(String(index + 1), 'LONG', 'CANCELLED')),
      page: query.page ?? 1,
      size: 100,
      total: 5000,
      pages: 50,
    }))
    const state = useOrders()
    state.selectedEncounterId.value = 'enc-1'
    await state.loadOrders()
    expect(state.orders.value).toHaveLength(ORDER_MAX_PAGES * 100)
    expect(state.ordersTotal.value).toBe(5000)
    expect(state.ordersTruncated.value).toBe(true)
  })
})

describe('出院门禁未关闭医嘱计数', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    useAuthStore().setSession({ userId: '2001', username: 'resident', roles: ['RESIDENT'], token: 'tok' })
    vi.restoreAllMocks()
  })

  it('按状态取后端 total 全量计数，不只数前 50 条', async () => {
    vi.spyOn(dischargeApi, 'fetchEncounterDischarge').mockResolvedValue(null)
    vi.spyOn(dischargeApi, 'fetchCharges').mockResolvedValue(
      { items: [], page: 1, size: 200, total: 0, pages: 0 } as never,
    )
    vi.spyOn(dischargeApi, 'fetchAccount').mockResolvedValue(null as never)
    vi.spyOn(emrApi, 'fetchInpatientRecords').mockResolvedValue(
      { items: [], page: 1, size: 100, total: 0, pages: 0 } as never,
    )
    const fetchSpy = vi.spyOn(orderApi, 'fetchOrders').mockImplementation(async (_encounterId, query) => ({
      // 每页只回 1 条样本，但 total 是全量：计数必须用 total。
      items: [order('1', 'LONG', query.status ?? 'ACTIVE')],
      page: 1,
      size: 1,
      total: query.status === 'PENDING_VERIFY' ? 37 : 58,
      pages: query.status === 'PENDING_VERIFY' ? 37 : 58,
    }))
    const vm = useDischarge()
    await vm.selectEncounter('enc-1')
    expect(fetchSpy.mock.calls.map((call) => call[1])).toEqual([
      { status: 'PENDING_VERIFY', page: 1, size: 1 },
      { status: 'ACTIVE', page: 1, size: 1 },
    ])
    expect(vm.openOrderCount.value).toBe(95)
  })
})
