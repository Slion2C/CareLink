import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, describe, expect, it, vi } from 'vitest'
import * as examApi from '../api/outpatientExam'
import type { ExamOrderView } from '../api/outpatientExam'
import { useOutpatientExam } from '../composables/useOutpatientExam'

function orderOf(id: string, overrides: Partial<ExamOrderView> = {}): ExamOrderView {
  return {
    examOrderId: id,
    examOrderNo: `EO-${id}`,
    registrationId: '60001',
    patientId: '10001',
    doctorId: '3001',
    departmentId: '1001',
    clinicalDiagnosis: '急性支气管炎',
    payOrderNo: `PAY-${id}`,
    payStatus: 'PENDING_PAYMENT',
    payerUserId: '10001',
    totalAmount: 25,
    itemCount: 1,
    allDone: false,
    adviceStatus: 'NONE',
    cancelState: 'NONE',
    version: 1,
    createdAt: '2026-12-26T01:00:00Z',
    items: [{
      examRequestId: `req-${id}`,
      medicalTechnologyId: '21',
      examType: 'INSPECTION',
      requestInfo: '常规检验',
      itemName: '血常规',
      itemPrice: 25,
      quantity: 1,
      examState: 'PENDING_PAY',
      checkInStatus: 'NOT_CHECKED_IN',
      equipmentId: null,
      assignReason: null,
      examResult: null,
      resultFileId: null,
      finishTime: null,
      executorDoctorId: null,
    }],
    ...overrides,
  }
}

afterEach(() => vi.restoreAllMocks())

describe('门诊检查单刷新恢复（高危2）', () => {
  it('loadByRegistration 从后端恢复列表并自动选中最新未撤销单（含缴费状态）', async () => {
    vi.spyOn(examApi, 'listExamOrdersByRegistration').mockResolvedValue([
      orderOf('7002', { payStatus: 'PAID' }),
      orderOf('7001', { cancelState: 'CANCELLED' }),
    ])
    const station = useOutpatientExam()
    const rows = await station.loadByRegistration('60001')
    expect(examApi.listExamOrdersByRegistration).toHaveBeenCalledWith('60001')
    expect(rows?.map((row) => row.examOrderId)).toEqual(['7002', '7001'])
    expect(station.ordersHistory.value.map((row) => row.examOrderId)).toEqual(['7002', '7001'])
    expect(station.currentOrder.value?.examOrderId).toBe('7002')
    expect(station.currentOrder.value?.payStatus).toBe('PAID')
  })

  it('恢复后可直接核验缴费并分项签到，状态回写列表', async () => {
    vi.spyOn(examApi, 'listExamOrdersByRegistration')
      .mockResolvedValue([orderOf('7001')])
    vi.spyOn(examApi, 'syncExamPayment')
      .mockResolvedValue(orderOf('7001', { payStatus: 'PAID', version: 2 }))
    vi.spyOn(examApi, 'checkInExamRequest').mockResolvedValue({
      examRequestId: 'req-7001',
      registrationId: '60001',
      checkInStatus: 'CHECKED_IN',
      checkedInAt: '2026-12-26T02:00:00Z',
      payStatus: 'PAID',
      examState: 'PAID',
    })
    const station = useOutpatientExam()
    await station.loadByRegistration('60001')
    const paid = await station.syncPayment(station.currentOrder.value!.examOrderId)
    expect(paid.payStatus).toBe('PAID')
    await station.checkInRequest('req-7001')
    expect(station.currentOrder.value?.items[0].checkInStatus).toBe('CHECKED_IN')
    expect(station.ordersHistory.value[0].payStatus).toBe('PAID')
  })

  it('切换挂号恢复不串单，迟到响应不回写', async () => {
    let resolveLate: (rows: ExamOrderView[]) => void = () => undefined
    vi.spyOn(examApi, 'listExamOrdersByRegistration').mockImplementation((regId) => {
      if (regId === '60001') {
        return new Promise((done) => { resolveLate = done })
      }
      return Promise.resolve([orderOf('8001', { registrationId: '60002', patientId: '10002' })])
    })
    const station = useOutpatientExam()
    const late = station.loadByRegistration('60001')
    await station.loadByRegistration('60002')
    expect(station.currentOrder.value?.examOrderId).toBe('8001')
    resolveLate([orderOf('7001')])
    await late
    expect(station.ordersHistory.value.map((row) => row.examOrderId)).toEqual(['8001'])
    expect(station.currentOrder.value?.registrationId).toBe('60002')
  })

  it('api/面板/工作站源码契约：按挂号拉取 + URL 持久化选中上下文', () => {
    const src = (path: string) => readFileSync(resolve(__dirname, '..', path), 'utf8')
    expect(src('api/outpatientExam.ts'))
      .toContain('`/outpatient-visits/${registrationId}/exam-orders`')
    const panel = src('components/outpatient/OutpatientExamPanel.vue')
    expect(panel).toContain('loadByRegistration')
    expect(panel).toContain('本挂号检查单')
    expect(panel).not.toContain('本次会话检查单')
    const station = src('views/OutpatientStationView.vue')
    expect(station).toContain('examStation.loadByRegistration')
    expect(station).toContain('syncSelectionToRoute')
    expect(station).toContain('route.query.step')
  })
})
