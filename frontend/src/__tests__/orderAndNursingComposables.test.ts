import { describe, it, expect, vi, beforeEach } from 'vitest'
import { DEFAULT_TIMEOUT_MS, http } from '../api/client'
import { createOrder, fetchOrders, submitOrder } from '../api/orders'
import { assignNursingTask, completeNursingTask, fetchNursingTasks, fetchWorkload } from '../api/nursing'
import { classifyVerifyFailure, useOrders, orderActionVisibility } from '../composables/useOrders'
import {
  buildExecutionResult,
  nursingActionVisibility,
  useNursing,
  visibleWards,
  workloadChartOption,
  workloadRowKey,
} from '../composables/useNursing'
import * as orderApi from '../api/orders'
import * as nursingApi from '../api/nursing'
import { rolePermissions } from '../composables/useRolePermissions'
import type { RoleCode } from '../types/api'
import { ApiError } from '../api/client'

const envelope = (data: unknown) => ({
  data: {
    code: 200,
    message: '成功',
    data,
    traceId: 'trace-t3b',
    timestamp: '2026-12-20T00:00:00Z',
  },
  status: 200,
  statusText: 'OK',
  headers: {},
  config: {},
})

const sampleOrder = {
  orderId: '9001',
  orderNo: 'ORD1',
  encounterId: 'enc-1',
  orderType: 'LONG',
  status: 'DRAFT',
  items: [],
  executionPlans: [],
  version: 0,
}

describe('order and nursing composables', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  it('calls order and nursing API paths with the idempotency key', async () => {
    const post = vi.spyOn(http, 'post').mockResolvedValue(envelope(sampleOrder) as never)
    const get = vi.spyOn(http, 'get').mockResolvedValue(envelope({
      items: [],
      page: 1,
      size: 50,
      total: 0,
      pages: 0,
    }) as never)

    await createOrder('enc-1', {
      orderType: 'LONG',
      startTime: '2026-12-20T01:00:00Z',
      items: [],
    }, 'idem-order-create')
    await submitOrder('9001', 0, 'idem-order-submit')
    await fetchOrders('enc-1', { status: 'ACTIVE', page: 1, size: 20 })

    expect(post).toHaveBeenNthCalledWith(
      1,
      '/encounters/enc-1/orders',
      expect.objectContaining({ orderType: 'LONG' }),
      expect.objectContaining({ headers: expect.objectContaining({ 'Idempotency-Key': 'idem-order-create' }) }),
    )
    expect(post).toHaveBeenNthCalledWith(
      2,
      '/orders/9001/submit',
      { version: 0 },
      expect.objectContaining({ headers: expect.objectContaining({ 'Idempotency-Key': 'idem-order-submit' }) }),
    )
    expect(get).toHaveBeenCalledWith('/encounters/enc-1/orders', {
      params: { status: 'ACTIVE', page: 1, size: 20 },
      timeout: DEFAULT_TIMEOUT_MS,
    })

    post.mockResolvedValue(envelope({ taskId: 't1', status: 'ASSIGNED', version: 2 }) as never)
    get.mockResolvedValue(envelope([]) as never)
    await assignNursingTask('t1', { nurseId: '4011', shiftCode: 'DAY', version: 1 }, 'idem-assign')
    await completeNursingTask('t1', {
      status: 'COMPLETED',
      version: 2,
      result: { pdaChecked: true, doubleCheckBy: '4010' },
    }, 'idem-complete')
    await fetchNursingTasks('ward-1', { date: '2026-12-20', status: 'PENDING', page: 1, size: 50 })
    await fetchWorkload('ward-1', { date: '2026-12-20' })

    expect(post).toHaveBeenCalledWith(
      '/nursing-tasks/t1/assign',
      { nurseId: '4011', shiftCode: 'DAY', version: 1 },
      expect.objectContaining({ headers: expect.objectContaining({ 'Idempotency-Key': 'idem-assign' }) }),
    )
    expect(post).toHaveBeenCalledWith(
      '/nursing-tasks/t1/complete',
      expect.objectContaining({
        status: 'COMPLETED',
        result: { pdaChecked: true, doubleCheckBy: '4010' },
      }),
      expect.objectContaining({ headers: expect.objectContaining({ 'Idempotency-Key': 'idem-complete' }) }),
    )
    expect(get).toHaveBeenCalledWith('/wards/ward-1/nursing-tasks', {
      params: { date: '2026-12-20', status: 'PENDING', page: 1, size: 50 },
      timeout: DEFAULT_TIMEOUT_MS,
    })
    expect(get).toHaveBeenCalledWith('/wards/ward-1/workload', { params: { date: '2026-12-20' }, timeout: DEFAULT_TIMEOUT_MS })
  })

  it('reuses one idempotency key until the order create succeeds', async () => {
    const failure = new ApiError({
      code: 50005,
      message: '状态冲突',
      traceId: 't',
      timestamp: '2026-12-20T00:00:00Z',
    })
    const spy = vi.spyOn(orderApi, 'createOrder')
      .mockRejectedValueOnce(failure)
      .mockRejectedValueOnce(failure)
      .mockResolvedValue(sampleOrder)
    vi.spyOn(orderApi, 'fetchOrders').mockResolvedValue({
      items: [sampleOrder],
      page: 1,
      size: 50,
      total: 1,
      pages: 1,
    })

    const state = useOrders()
    state.selectedEncounterId.value = 'enc-1'
    const body = {
      orderType: 'LONG',
      startTime: '2026-12-20T01:00:00Z',
      items: [],
    }
    await expect(state.createOrder(body)).rejects.toBe(failure)
    await expect(state.createOrder(body)).rejects.toBe(failure)
    await state.createOrder(body)
    await state.createOrder(body)

    const keys = spy.mock.calls.map((call) => call[2])
    expect(keys[0]).toBe(keys[1])
    expect(keys[2]).toBe(keys[0])
    expect(keys[3]).not.toBe(keys[0])
    expect(keys[0]?.length).toBeGreaterThan(0)
  })

  it('packages high-risk doubleCheckBy and keeps a stable complete key', async () => {
    expect(buildExecutionResult(true, ' 4010 ')).toEqual({ pdaChecked: true, doubleCheckBy: '4010' })
    expect(buildExecutionResult(false, '   ')).toEqual({ pdaChecked: false })

    const failure = new ApiError({
      code: 50001,
      message: '需要双核',
      traceId: 't',
      timestamp: '2026-12-20T00:00:00Z',
    })
    const spy = vi.spyOn(nursingApi, 'completeNursingTask')
      .mockRejectedValueOnce(failure)
      .mockResolvedValue({ taskId: 't1', status: 'COMPLETED', version: 3 })
    vi.spyOn(nursingApi, 'fetchNursingTasks').mockResolvedValue({
      items: [],
      page: 1,
      size: 50,
      total: 0,
      pages: 0,
    })
    vi.spyOn(nursingApi, 'fetchWorkload').mockResolvedValue([])

    const state = useNursing()
    state.selectedWardId.value = 'ward-1'
    const task = { taskId: 't1', status: 'IN_PROGRESS', version: 2, highRisk: true }
    const input = { status: 'COMPLETED', note: '双人核对', pdaChecked: true, doubleCheckBy: '4010' }
    await expect(state.completeTask(task, input)).rejects.toBe(failure)
    await state.completeTask(task, input)

    expect(spy.mock.calls[0]?.[1].result).toEqual({ pdaChecked: true, doubleCheckBy: '4010' })
    expect(spy.mock.calls[0]?.[2]).toBe(spy.mock.calls[1]?.[2])
  })

  it('builds a stacked workload chart and gates seven roles', () => {
    const option = workloadChartOption([
      {
        wardId: '1',
        nurseId: '4011',
        nurseName: '护士',
        statDate: '2026-12-20',
        shiftCode: 'DAY',
        taskTotal: 6,
        taskCompleted: 1,
        taskPending: 2,
        taskSkipped: 3,
        workloadPoints: 1.5,
        generatedAt: '2026-12-20T02:00:00Z',
      },
    ])
    expect(option.series[0]).toMatchObject({ name: '已完成', type: 'bar', data: [1] })
    expect(option.series[0]).not.toHaveProperty('stack')
    expect(option.series[1]).toMatchObject({ name: '待执行', data: [2] })
    expect(option.series[1]).not.toHaveProperty('stack')
    expect(option.series[2]).toMatchObject({ name: '已跳过', data: [3] })
    expect(option.series[2]).not.toHaveProperty('stack')
    expect(option.series[3]).toMatchObject({ name: '工作量点数', type: 'line', yAxisIndex: 1, data: [1.5] })
    expect(option.xAxis.data).toEqual(['护士 · 白班'])
    expect(option.yAxis).toHaveLength(2)

    const roles: RoleCode[] = ['RESIDENT', 'ATTENDING', 'CHIEF', 'NURSE', 'HEAD_NURSE', 'QC_OFFICER', 'ADMIN']
    const matrix = Object.fromEntries(roles.map((role) => [role, rolePermissions([role])]))
    expect(orderActionVisibility(matrix.RESIDENT, 'DRAFT').canSubmit).toBe(true)
    expect(orderActionVisibility(matrix.ATTENDING, 'ACTIVE').canStop).toBe(true)
    expect(orderActionVisibility(matrix.CHIEF, 'PENDING_VERIFY').canVerify).toBe(false)
    expect(orderActionVisibility(matrix.NURSE, 'PENDING_VERIFY').canVerify).toBe(true)
    expect(orderActionVisibility(matrix.NURSE, 'DRAFT').canSubmit).toBe(false)
    expect(orderActionVisibility(matrix.HEAD_NURSE, 'PENDING_VERIFY').canReject).toBe(true)
    expect(orderActionVisibility(matrix.QC_OFFICER, 'ACTIVE').canStop).toBe(false)
    expect(orderActionVisibility(matrix.ADMIN, 'DRAFT').canCreate).toBe(false)

    expect(nursingActionVisibility(matrix.HEAD_NURSE, 'PENDING').canAssign).toBe(true)
    expect(nursingActionVisibility(matrix.NURSE, 'PENDING').canAssign).toBe(false)
    expect(nursingActionVisibility(matrix.NURSE, 'ASSIGNED').canStart).toBe(true)
    expect(nursingActionVisibility(matrix.NURSE, 'IN_PROGRESS').canStart).toBe(false)
    expect(nursingActionVisibility(matrix.NURSE, 'IN_PROGRESS').canComplete).toBe(true)
    expect(nursingActionVisibility(matrix.NURSE, 'DELAYED').canSkip).toBe(true)
    expect(nursingActionVisibility(matrix.NURSE, 'COMPLETED').canComplete).toBe(false)
    expect(nursingActionVisibility(matrix.QC_OFFICER, 'PENDING').canAssign).toBe(false)
    expect(nursingActionVisibility(matrix.ADMIN, 'ASSIGNED').canStart).toBe(false)
    expect(nursingActionVisibility(matrix.RESIDENT, 'PENDING').canComplete).toBe(false)
    expect(matrix.ATTENDING.canManageOrders).toBe(true)
    expect(matrix.CHIEF.canExecuteNursingTasks).toBe(false)
  })

  it('keeps workload row keys unique per shift and prefers an authorized ward', () => {
    const day = workloadRowKey({ nurseId: '4011', shiftCode: 'DAY' })
    const evening = workloadRowKey({ nurseId: '4011', shiftCode: 'EVENING' })
    expect(day).toBe('4011-DAY')
    expect(evening).toBe('4011-EVENING')
    expect(day).not.toBe(evening)

    const wards = [
      { wardId: '11', wardCode: 'W-A' },
      { wardId: '22', wardCode: 'W-B' },
    ]
    expect(visibleWards(wards, ['W-B'])).toEqual([{ wardId: '22', wardCode: 'W-B' }])
    expect(visibleWards(wards, ['11'])).toEqual([{ wardId: '11', wardCode: 'W-A' }])
    // wardIds 空：无角色/科室信息时为空，护士/护士长病区级读可见全部本地病区
    expect(visibleWards(wards, [])).toEqual([])
    expect(visibleWards(wards, [], { roles: ['HEAD_NURSE'], departmentId: '201' })).toEqual(wards)
    expect(visibleWards(wards, [], { roles: ['NURSE'], departmentId: '201' })).toEqual(wards)
    expect(visibleWards(wards, ['W-MISSING'])).toEqual([])
  })

  it('classifies verify failures without the view reading ApiError', () => {
    expect(classifyVerifyFailure(new ApiError({
      code: 50010,
      message: '过敏查询返回空响应',
      traceId: 'trace',
      timestamp: '2026-12-20T00:00:00Z',
    }))).toBe('dependency')
    expect(classifyVerifyFailure(new ApiError({
      code: 50005,
      message: '药品与患者过敏原冲突',
      traceId: 'trace',
      timestamp: '2026-12-20T00:00:00Z',
    }))).toBe('conflict')
    expect(classifyVerifyFailure(new Error('网络失败'))).toBe('other')
  })
})
