import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import type { AxiosHeaders, InternalAxiosRequestConfig } from 'axios'
import { ApiError, http, resetApiClientForTests } from '../api/client'
import { InpatientErrorCode } from '../types/api'
import * as callApi from '../api/outpatientCall'
import type {
  OutpatientCallQueueView,
  OutpatientCallView,
  OutpatientCheckInView,
} from '../api/outpatientCall'
import * as allergyApi from '../api/allergy'
import type { AllergyEventView, AllergyProfileView, AllergyReviewView } from '../api/allergy'
import type { PageResult } from '../api/paging'
import * as examApi from '../api/outpatientExam'
import type { ExamCheckInView, ExamOrderView } from '../api/outpatientExam'
import * as rxApi from '../api/outpatientPrescription'
import type {
  ArchivePrescriptionEmrView,
  PharmacyCheckInView,
  PrescriptionView,
} from '../api/outpatientPrescription'
import { useOutpatientCall } from '../composables/useOutpatientCall'
import { useAllergy } from '../composables/useAllergy'
import { useOutpatientExam } from '../composables/useOutpatientExam'
import { useOutpatientPrescription } from '../composables/useOutpatientPrescription'
import {
  callResultMatchesVisitDate,
  createPayerUserIdState,
  markPayerManuallyEdited,
  payerUserIdForPatientChange,
  visibleCurrentCall,
} from '../components/outpatient/outpatientPanelHelpers'
import { emptyWriteKey, resetWriteKey, stableWriteKey } from '../utils/stableWriteKey'

function deferred<T>() {
  let resolve: (value: T) => void = () => undefined
  let reject: (reason?: unknown) => void = () => undefined
  const promise = new Promise<T>((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
}

function apiError(code: number, message: string): ApiError {
  return new ApiError({
    code,
    message,
    traceId: 'tr-w7d1-race',
    timestamp: '2026-12-22T00:00:00Z',
  })
}

function fullUrlOf(baseURL: string, url: string): string {
  const base = baseURL.replace(/\/+$/, '')
  if (/^https?:\/\//i.test(url) || url.startsWith(base + '/')) {
    return url
  }
  return `${base}${url.startsWith('/') ? '' : '/'}${url}`
}

function profileOf(patientId: string, status = 'NONE_KNOWN', version = 0): AllergyProfileView {
  return {
    patientId,
    allergyStatus: status,
    version,
    reviewedBy: null,
    reviewedAt: null,
    updatedAt: '2026-12-22T00:00:00Z',
    items: [],
  }
}

function callView(registrationId: string, visitDate: string): OutpatientCallView {
  return {
    registrationId,
    patientId: '10001',
    doctorId: '3001',
    departmentId: '1001',
    visitDate,
    queueNo: 1,
    status: 'IN_PROGRESS',
    calledAt: '2026-12-22T01:00:00Z',
    calledBy: '3001',
    callCount: 1,
    skipReason: null,
  }
}

function queueOf(visitDate: string, registrationId: string): OutpatientCallQueueView {
  return {
    doctorId: '3001',
    visitDate,
    currentCall: null,
    waiting: [
      {
        registrationId,
        patientId: '10001',
        doctorId: '3001',
        departmentId: '1001',
        visitDate,
        queueNo: 1,
        status: 'CHECKED_IN',
        calledAt: null,
        calledBy: null,
        callCount: 0,
        skipReason: null,
      },
    ],
  }
}

function checkInViewOf(registrationId: string, visitDate = '2026-12-22'): OutpatientCheckInView {
  return {
    registrationId,
    patientId: '10001',
    doctorId: '3001',
    departmentId: '1001',
    visitDate,
    queueNo: 1,
    status: 'CHECKED_IN',
    checkedInAt: '2026-12-22T01:00:00Z',
  }
}

function allergyEventOf(patientId: string, eventId: string): AllergyEventView {
  return {
    eventId,
    patientId,
    allergyId: null,
    profileVersion: 1,
    action: 'REVIEW',
    actorUserId: '3001',
    reason: null,
    snapshot: null,
    createdAt: '2026-12-22T00:00:00Z',
  }
}

function pageOf<T>(items: T[]): PageResult<T> {
  return {
    items,
    page: 1,
    size: 10,
    total: items.length,
    pages: 1,
  }
}

function examCheckInOf(examRequestId: string): ExamCheckInView {
  return {
    examRequestId,
    registrationId: '60001',
    checkInStatus: 'CHECKED_IN',
    checkedInAt: '2026-12-22T02:00:00Z',
    payStatus: 'PAID',
    examState: 'PENDING',
  }
}

function archiveViewOf(prescriptionId: string, registrationId: string): ArchivePrescriptionEmrView {
  return {
    prescriptionId,
    registrationId,
    recordId: `rec-${prescriptionId}`,
    versionId: `ver-${prescriptionId}`,
    archiveId: `arc-${prescriptionId}`,
    archiveNo: `AN-${prescriptionId}`,
    fileId: `file-${prescriptionId}`,
    status: 'ACTIVE',
    archivedAt: '2026-12-22T00:00:00Z',
  }
}

function pharmacyCheckInOf(
  prescriptionId: string,
  prescriptionNo: string,
): PharmacyCheckInView {
  return {
    prescriptionId,
    prescriptionNo,
    registrationId: '60001',
    patientId: '10001',
    checkInStatus: 'CHECKED_IN',
    checkedInAt: '2026-12-22T01:00:00Z',
    pharmacyStatus: 'CHECKED_IN',
  }
}

function examOrderOf(examOrderId: string, overrides: Partial<ExamOrderView> = {}): ExamOrderView {
  return {
    examOrderId,
    examOrderNo: `EO-${examOrderId}`,
    registrationId: '60001',
    patientId: '10001',
    doctorId: '3001',
    departmentId: '1001',
    clinicalDiagnosis: '急性支气管炎',
    payOrderNo: null,
    payStatus: 'PENDING_PAYMENT',
    payerUserId: '10001',
    totalAmount: 25,
    itemCount: 1,
    allDone: false,
    adviceStatus: 'NONE',
    cancelState: 'NONE',
    version: 1,
    items: [
      {
        examRequestId: `req-${examOrderId}`,
        medicalTechnologyId: '21',
        examType: 'INSPECTION',
        requestInfo: '血常规',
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
      },
    ],
    ...overrides,
  }
}

function prescriptionOf(
  prescriptionId: string,
  registrationId: string,
  overrides: Partial<PrescriptionView> = {},
): PrescriptionView {
  return {
    prescriptionId,
    prescriptionNo: `CF-${prescriptionId}`,
    registrationId,
    patientId: '10001',
    doctorId: '3001',
    departmentId: '1001',
    diagnosis: '急性支气管炎',
    examOrderId: null,
    previousPrescriptionNo: null,
    pharmacyStatus: 'CONFIRMED',
    payOrderNo: null,
    payStatus: null,
    payerUserId: null,
    refundNo: null,
    shortages: null,
    checkInTime: null,
    callTime: null,
    arriveTime: null,
    reviewResult: null,
    reviewRemark: null,
    returnReason: null,
    pharmacistId: null,
    dispensedAt: null,
    createdAt: '2026-12-22T00:00:00Z',
    updatedAt: '2026-12-22T00:00:00Z',
    version: 0,
    totalAmount: 36,
    interactionUnchecked: false,
    interactionWarnings: [],
    items: [],
    ...overrides,
  }
}

function okEnvelope(config: InternalAxiosRequestConfig, data: unknown) {
  return {
    data: {
      code: 200,
      message: '成功',
      data,
      traceId: 'tr-race',
      timestamp: '2026-12-22T00:00:00Z',
    },
    status: 200,
    statusText: 'OK',
    headers: {} as AxiosHeaders,
    config,
  }
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.restoreAllMocks()
})

afterEach(() => {
  vi.restoreAllMocks()
  resetApiClientForTests()
  http.defaults.adapter = undefined
  http.defaults.baseURL = '/api/inpatient/v1'
})

describe('Wave 7D-1 Outpatient Station Race & API BaseURL', () => {
  it('useOutpatientCall drops stale queue on date switch/dispose and reuses stable write key on retry', async () => {
    const gateA = deferred<void>()
    const gateB = deferred<void>()
    const queues: Record<string, OutpatientCallQueueView> = {
      '2026-12-21': queueOf('2026-12-21', '60001'),
      '2026-12-22': queueOf('2026-12-22', '60002'),
      '2026-12-23': queueOf('2026-12-23', '60003'),
    }
    vi.spyOn(callApi, 'getOutpatientCallQueue').mockImplementation(async (visitDate) => {
      if (visitDate === '2026-12-21') await gateA.promise
      if (visitDate === '2026-12-22') await gateB.promise
      return queues[visitDate ?? ''] ?? queueOf(visitDate ?? '', '60000')
    })

    const station = useOutpatientCall()
    const first = station.loadQueue('2026-12-21')
    await vi.waitFor(() => expect(callApi.getOutpatientCallQueue).toHaveBeenCalledWith('2026-12-21'))
    const second = station.loadQueue('2026-12-22')
    await vi.waitFor(() => expect(callApi.getOutpatientCallQueue).toHaveBeenCalledWith('2026-12-22'))
    gateB.resolve()
    await second
    expect(station.queue.value?.visitDate).toBe('2026-12-22')
    gateA.resolve()
    await first
    expect(station.queue.value?.visitDate).toBe('2026-12-22')

    // dispose 后迟到的队列/写结果均不得回写
    const gateC = deferred<void>()
    const gateWrite = deferred<OutpatientCheckInView>()
    vi.spyOn(callApi, 'getOutpatientCallQueue').mockImplementation(async () => {
      await gateC.promise
      return queues['2026-12-23']
    })
    vi.spyOn(callApi, 'checkInOutpatientVisit').mockImplementation(async () => gateWrite.promise)
    const lateLoad = station.loadQueue('2026-12-23')
    await vi.waitFor(() => expect(callApi.getOutpatientCallQueue).toHaveBeenCalledWith('2026-12-23'))
    station.checkIn('60003')
    await vi.waitFor(() => expect(callApi.checkInOutpatientVisit).toHaveBeenCalledTimes(1))
    station.dispose()
    gateC.resolve()
    gateWrite.resolve(checkInViewOf('60003'))
    await lateLoad
    expect(station.queue.value?.visitDate).toBe('2026-12-22')
    expect(station.lastCheckIn.value).toBeNull()
    expect(station.loading.value).toBe(false)

    // 失败后同负载复用原键，参数变化换新键
    const keys: string[] = []
    vi.spyOn(callApi, 'checkInOutpatientVisit').mockImplementation(async (registrationId, key) => {
      keys.push(key ?? '')
      if (keys.length === 1) {
        throw apiError(InpatientErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE, '外部服务暂不可用')
      }
      return checkInViewOf(registrationId)
    })
    const retryStation = useOutpatientCall()
    await expect(retryStation.checkIn('60001')).rejects.toThrow('外部服务暂不可用')
    expect(retryStation.errorMessage.value).toContain('外部服务暂不可用')
    await retryStation.checkIn('60001')
    await retryStation.checkIn('60002')
    expect(keys).toHaveLength(3)
    expect(keys[0]).toBe(keys[1])
    expect(keys[2]).not.toBe(keys[1])

    // stableWriteKey 纯函数语义：同负载复用、内容变化换键、reset 后换键
    const bag = emptyWriteKey()
    const key1 = stableWriteKey(bag, { action: 'x', value: 1 })
    expect(stableWriteKey(bag, { action: 'x', value: 1 })).toBe(key1)
    const key2 = stableWriteKey(bag, { action: 'x', value: 2 })
    expect(key2).not.toBe(key1)
    resetWriteKey(bag)
    expect(stableWriteKey(bag, { action: 'x', value: 2 })).not.toBe(key2)
  })

  it('useOutpatientCall clears old-date lastCall/lastCheckIn on visitDate switch and ignores stale old-date call write', async () => {
    const gateQueueNext = deferred<void>()
    vi.spyOn(callApi, 'getOutpatientCallQueue').mockImplementation(async (visitDate) => {
      if (visitDate === '2026-12-22') {
        await gateQueueNext.promise
      }
      return queueOf(visitDate ?? '', visitDate === '2026-12-21' ? '60001' : '60002')
    })
    const pendingOldCall = deferred<OutpatientCallView>()
    const callSpy = vi.spyOn(callApi, 'callOutpatientPatient')
    callSpy.mockImplementationOnce(async (registrationId) => callView(registrationId, '2026-12-21'))
    callSpy.mockImplementationOnce(() => pendingOldCall.promise)
    vi.spyOn(callApi, 'checkInOutpatientVisit')
      .mockResolvedValue(checkInViewOf('60001', '2026-12-21'))

    const station = useOutpatientCall()
    await station.loadQueue('2026-12-21')
    expect(station.queue.value?.visitDate).toBe('2026-12-21')
    await station.callPatient('60001')
    await station.checkIn('60001')
    expect(station.lastCall.value?.registrationId).toBe('60001')
    expect(station.lastCall.value?.visitDate).toBe('2026-12-21')
    expect(station.lastCheckIn.value?.registrationId).toBe('60001')

    const staleCall = station.callPatient('60003')
    await vi.waitFor(() => expect(callApi.callOutpatientPatient).toHaveBeenCalledTimes(2))

    const switching = station.loadQueue('2026-12-22')
    expect(station.lastCall.value).toBeNull()
    expect(station.lastCheckIn.value).toBeNull()
    gateQueueNext.resolve()
    await switching
    expect(station.queue.value?.visitDate).toBe('2026-12-22')

    pendingOldCall.resolve(callView('60003', '2026-12-21'))
    await staleCall
    expect(station.lastCall.value).toBeNull()
    expect(station.lastCheckIn.value).toBeNull()

    // 面板仅在叫号日期与当前 activeVisitDate 一致时展示，旧日期叫号卡片绝不显示为当前
    const oldCall = callView('60001', '2026-12-21')
    expect(visibleCurrentCall(null, oldCall, '2026-12-22')).toBeNull()
    expect(visibleCurrentCall(oldCall, null, '2026-12-22')).toBeNull()
    expect(visibleCurrentCall(null, oldCall, '2026-12-21')?.registrationId).toBe('60001')
    expect(visibleCurrentCall(callView('60002', '2026-12-22'), oldCall, '2026-12-22')?.registrationId)
      .toBe('60002')
    expect(callResultMatchesVisitDate(oldCall, '2026-12-21')).toBe(true)
    expect(callResultMatchesVisitDate(oldCall, '2026-12-22')).toBe(false)
    expect(callResultMatchesVisitDate(null, '2026-12-22')).toBe(false)
  })

  it('useAllergy drops stale profile on patient switch, refreshes conflict only in same patient context, and keeps error', async () => {
    const gateA = deferred<void>()
    const gateB = deferred<void>()
    const profiles: Record<string, AllergyProfileView> = {
      '10001': profileOf('10001', 'UNKNOWN', 0),
      '10002': profileOf('10002', 'NONE_KNOWN', 2),
      '10003': profileOf('10003', 'NONE_KNOWN', 3),
    }
    let impl = async (patientId: string): Promise<AllergyProfileView> => {
      if (patientId === '10001') await gateA.promise
      if (patientId === '10002') await gateB.promise
      return profiles[patientId] ?? profileOf(patientId)
    }
    const getSpy = vi.spyOn(allergyApi, 'getAllergyProfile').mockImplementation((patientId) => impl(patientId))

    const allergy = useAllergy()
    const first = allergy.loadProfile('10001', { purpose: 'OUTPATIENT', registrationId: '60001' })
    await vi.waitFor(() => expect(getSpy).toHaveBeenCalledWith('10001', { purpose: 'OUTPATIENT', registrationId: '60001' }))
    const second = allergy.loadProfile('10002', { purpose: 'OUTPATIENT', registrationId: '60002' })
    await vi.waitFor(() => expect(getSpy).toHaveBeenCalledWith('10002', { purpose: 'OUTPATIENT', registrationId: '60002' }))
    gateB.resolve()
    await second
    expect(allergy.profile.value?.patientId).toBe('10002')
    gateA.resolve()
    await first
    expect(allergy.profile.value?.patientId).toBe('10002')

    // dispose 后迟到响应丢弃
    const gateC = deferred<void>()
    impl = async () => {
      await gateC.promise
      return profiles['10003']
    }
    const late = allergy.loadProfile('10003')
    await vi.waitFor(() => expect(getSpy).toHaveBeenCalledWith('10003', undefined))
    allergy.dispose()
    gateC.resolve()
    await late
    expect(allergy.profile.value?.patientId).toBe('10002')
    expect(allergy.loading.value).toBe(false)

    // 同患者 50007 冲突：独立 scope 刷新最新档案并保留冲突错误
    let refreshVersion = 0
    const samePatientSpy = vi.spyOn(allergyApi, 'getAllergyProfile').mockImplementation(async (patientId) => {
      const version = refreshVersion++
      return profileOf(patientId, version === 0 ? 'UNKNOWN' : 'NONE_KNOWN', version)
    })
    vi.spyOn(allergyApi, 'reviewAllergy').mockRejectedValueOnce(
      apiError(InpatientErrorCode.VERSION_CONFLICT, '过敏档案版本冲突，请刷新'),
    )
    const same = useAllergy()
    await same.loadProfile('10001')
    await expect(same.reviewAllergy('10001', { version: 0, decision: 'NONE_KNOWN' })).rejects.toThrow('冲突')
    expect(same.errorMessage.value).toContain('冲突')
    expect(same.profile.value?.version).toBe(1)
    expect(samePatientSpy).toHaveBeenCalledTimes(2)

    // 冲突挂起期间切换患者：迟到冲突不得刷新/覆盖/污染新患者错误态
    const pendingConflict = deferred<AllergyReviewView>()
    let nextProfileVersion = 0
    const switchSpy = vi.spyOn(allergyApi, 'getAllergyProfile').mockImplementation(async (patientId) =>
      profileOf(patientId, patientId === '10002' ? 'UNKNOWN' : 'NONE_KNOWN', nextProfileVersion++))
    vi.spyOn(allergyApi, 'reviewAllergy').mockImplementation(() => pendingConflict.promise)
    const switched = useAllergy()
    await switched.loadProfile('10001', { purpose: 'OUTPATIENT', registrationId: '60001' })
    const conflictCall = switched.reviewAllergy('10001', {
      version: 0,
      decision: 'NONE_KNOWN',
      purpose: 'OUTPATIENT',
      registrationId: '60001',
    })
    await vi.waitFor(() => expect(allergyApi.reviewAllergy).toHaveBeenCalledTimes(1))
    await switched.loadProfile('10002', { purpose: 'OUTPATIENT', registrationId: '60002' })
    expect(switched.profile.value?.patientId).toBe('10002')
    const callsBeforeConflict = switchSpy.mock.calls.length
    pendingConflict.reject(apiError(InpatientErrorCode.VERSION_CONFLICT, '过敏档案版本冲突，请刷新'))
    await expect(conflictCall).rejects.toThrow('冲突')
    expect(switched.profile.value?.patientId).toBe('10002')
    expect(switched.errorMessage.value).toBe('')
    expect(switchSpy.mock.calls.length).toBe(callsBeforeConflict)
  })

  it('useAllergy resetContext clears old NONE_KNOWN immediately and interleaved old patient profile/history never pollutes new patient', async () => {
    const profileAGate = deferred<void>()
    const historyAGate = deferred<void>()
    const getSpy = vi.spyOn(allergyApi, 'getAllergyProfile').mockImplementation(async (patientId) => {
      if (patientId === '10001') {
        await profileAGate.promise
        return profileOf('10001', 'UNKNOWN', 1)
      }
      return profileOf(patientId, 'NONE_KNOWN', 2)
    })
    const historySpy = vi.spyOn(allergyApi, 'listAllergyHistory').mockImplementation(async (patientId) => {
      if (patientId === '10001') {
        await historyAGate.promise
        return pageOf([allergyEventOf('10001', 'event-a')])
      }
      return pageOf([allergyEventOf(patientId, `event-${patientId}`)])
    })

    const station = useAllergy()
    await station.loadProfile('10002')
    await station.loadHistory('10002')
    expect(station.profile.value?.allergyStatus).toBe('NONE_KNOWN')
    expect(station.history.value[0]?.patientId).toBe('10002')

    station.resetContext()
    expect(station.profile.value).toBeNull()
    expect(station.isAllergyUnknown.value).toBe(false)
    expect(station.history.value).toEqual([])
    expect(station.loading.value).toBe(false)
    expect(station.historyLoading.value).toBe(false)
    expect(station.errorMessage.value).toBe('')

    // 旧患者 A 的档案/历史均延迟返回，同时切换到新患者 B
    const profileA = station.loadProfile('10001', {
      purpose: 'OUTPATIENT',
      registrationId: '60001',
    })
    await vi.waitFor(() => expect(getSpy).toHaveBeenCalledWith('10001', {
      purpose: 'OUTPATIENT',
      registrationId: '60001',
    }))
    const historyA = station.loadHistory('10001', {
      purpose: 'OUTPATIENT',
      registrationId: '60001',
      page: 1,
      size: 10,
    })
    await vi.waitFor(() => expect(historySpy).toHaveBeenCalledWith('10001', {
      purpose: 'OUTPATIENT',
      registrationId: '60001',
      page: 1,
      size: 10,
    }))
    const profileB = station.loadProfile('10002', {
      purpose: 'OUTPATIENT',
      registrationId: '60002',
    })
    await profileB
    expect(station.profile.value?.patientId).toBe('10002')
    expect(station.profile.value?.allergyStatus).toBe('NONE_KNOWN')
    await station.loadHistory('10002', { page: 1, size: 10 })
    expect(station.history.value.map((item) => item.patientId)).toEqual(['10002'])

    profileAGate.resolve()
    await profileA
    expect(station.profile.value?.patientId).toBe('10002')
    expect(station.profile.value?.allergyStatus).toBe('NONE_KNOWN')
    historyAGate.resolve()
    await historyA
    expect(station.history.value.map((item) => item.patientId)).toEqual(['10002'])

    // loadHistory 绝不改写档案 activePatientId：当前为 B 时拒绝旧患者 A 历史且不发起请求
    const historyCallsBeforeRejected = historySpy.mock.calls.length
    const rejected = await station.loadHistory('10001')
    expect(rejected).toBeNull()
    expect(historySpy.mock.calls.length).toBe(historyCallsBeforeRejected)

    // resetContext 使在途档案/历史请求全部失效
    const lateProfileGate = deferred<void>()
    const lateHistoryGate = deferred<void>()
    getSpy.mockImplementation(async (patientId) => {
      await lateProfileGate.promise
      return profileOf(patientId, 'HAS_ALLERGY', 9)
    })
    historySpy.mockImplementation(async (patientId) => {
      await lateHistoryGate.promise
      return pageOf([allergyEventOf(patientId, 'event-late')])
    })
    const lateProfile = station.loadProfile('10003')
    await vi.waitFor(() => expect(getSpy).toHaveBeenCalledWith('10003', undefined))
    station.resetContext()
    lateProfileGate.resolve()
    await lateProfile
    expect(station.profile.value).toBeNull()

    const lateHistory = station.loadHistory('10003')
    await vi.waitFor(() => expect(historySpy).toHaveBeenCalledWith('10003', undefined))
    station.resetContext()
    lateHistoryGate.resolve()
    await lateHistory
    expect(station.history.value).toEqual([])
  })

  it('useOutpatientExam drops stale order on switch/dispose, preserves 50010 error and never fakes PAID', async () => {
    const gateA = deferred<void>()
    const gateB = deferred<void>()
    const gateC = deferred<void>()
    const orders: Record<string, ExamOrderView> = {
      A: examOrderOf('A'),
      B: examOrderOf('B'),
      C: examOrderOf('C'),
      '7001': examOrderOf('7001', { payStatus: 'PENDING_PAYMENT', version: 1 }),
    }
    vi.spyOn(examApi, 'getExamOrder').mockImplementation(async (examOrderId) => {
      if (examOrderId === 'A') await gateA.promise
      if (examOrderId === 'B') await gateB.promise
      if (examOrderId === 'C') await gateC.promise
      return orders[examOrderId] ?? examOrderOf(examOrderId)
    })

    const station = useOutpatientExam()
    const first = station.loadOrder('A')
    await vi.waitFor(() => expect(examApi.getExamOrder).toHaveBeenCalledWith('A'))
    const second = station.loadOrder('B')
    await vi.waitFor(() => expect(examApi.getExamOrder).toHaveBeenCalledWith('B'))
    gateB.resolve()
    await second
    expect(station.currentOrder.value?.examOrderId).toBe('B')
    gateA.resolve()
    await first
    expect(station.currentOrder.value?.examOrderId).toBe('B')
    expect(station.ordersHistory.value.map((item) => item.examOrderId)).toEqual(['B'])

    const late = station.loadOrder('C')
    await vi.waitFor(() => expect(examApi.getExamOrder).toHaveBeenCalledWith('C'))
    station.dispose()
    gateC.resolve()
    await late
    expect(station.currentOrder.value?.examOrderId).toBe('B')
    expect(station.loading.value).toBe(false)

    // 50010 保留错误且不伪造 PAID；同键重试复用稳定 key
    const syncKeys: string[] = []
    vi.spyOn(examApi, 'syncExamPayment').mockImplementation(async (examOrderId, key) => {
      syncKeys.push(key ?? '')
      if (syncKeys.length === 1) {
        throw apiError(InpatientErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE, '缴费服务暂不可用')
      }
      return examOrderOf(examOrderId, { payStatus: 'PAID', payOrderNo: 'PAY-7001', version: 2 })
    })
    const exam = useOutpatientExam()
    await exam.loadOrder('7001')
    expect(exam.currentOrder.value?.payStatus).toBe('PENDING_PAYMENT')
    await expect(exam.syncPayment('7001')).rejects.toThrow('缴费服务暂不可用')
    expect(exam.errorMessage.value).toContain('缴费服务暂不可用')
    expect(exam.currentOrder.value?.payStatus).toBe('PENDING_PAYMENT')
    await exam.syncPayment('7001')
    expect(exam.currentOrder.value?.payStatus).toBe('PAID')
    expect(syncKeys[0]).toBe(syncKeys[1])
  })

  it('useOutpatientExam.resetContext clears order state and late write results', async () => {
    const lateGate = deferred<void>()
    const getSpy = vi.spyOn(examApi, 'getExamOrder')
    getSpy.mockResolvedValueOnce(examOrderOf('7001', { payStatus: 'PAID' }))
    vi.spyOn(examApi, 'checkInExamRequest')
      .mockResolvedValue(examCheckInOf('req-7001'))

    const station = useOutpatientExam()
    await station.loadOrder('7001')
    expect(station.currentOrder.value?.examOrderId).toBe('7001')
    await station.checkInRequest('req-7001')
    expect(station.lastCheckIn.value?.examRequestId).toBe('req-7001')
    expect(station.ordersHistory.value.map((item) => item.examOrderId)).toContain('7001')

    station.resetContext()
    expect(station.currentOrder.value).toBeNull()
    expect(station.ordersHistory.value).toEqual([])
    expect(station.lastCheckIn.value).toBeNull()
    expect(station.errorMessage.value).toBe('')

    // resetContext 后迟到的旧检查单响应绝不回写
    getSpy.mockImplementationOnce(async () => {
      await lateGate.promise
      return examOrderOf('7002')
    })
    const lateLoad = station.loadOrder('7002')
    await vi.waitFor(() => expect(getSpy).toHaveBeenCalledWith('7002'))
    station.resetContext()
    lateGate.resolve()
    await lateLoad
    expect(station.currentOrder.value).toBeNull()
    expect(station.ordersHistory.value).toEqual([])

    // resetContext 后迟到的缴费同步结果绝不回写为 PAID
    getSpy.mockResolvedValueOnce(examOrderOf('7001', { payStatus: 'PENDING_PAYMENT' }))
    await station.loadOrder('7001')
    const pendingSync = deferred<ExamOrderView>()
    vi.spyOn(examApi, 'syncExamPayment').mockImplementation(() => pendingSync.promise)
    const syncCall = station.syncPayment('7001')
    await vi.waitFor(() => expect(examApi.syncExamPayment).toHaveBeenCalledTimes(1))
    station.resetContext()
    pendingSync.resolve(examOrderOf('7001', { payStatus: 'PAID', version: 2 }))
    await syncCall
    expect(station.currentOrder.value).toBeNull()
    expect(station.ordersHistory.value).toEqual([])
    expect(station.errorMessage.value).toBe('')
  })

  it('useOutpatientPrescription drops stale registration lists/create results and syncs interaction warnings', async () => {
    const gateA = deferred<void>()
    const gateB = deferred<void>()
    const gateC = deferred<void>()
    vi.spyOn(rxApi, 'listPrescriptionsByRegistration').mockImplementation(async (registrationId) => {
      if (registrationId === '60001') await gateA.promise
      if (registrationId === '60002') await gateB.promise
      if (registrationId === '60003') await gateC.promise
      return [prescriptionOf(`rx-${registrationId}`, registrationId)]
    })

    const station = useOutpatientPrescription()
    const first = station.loadByRegistration('60001')
    await vi.waitFor(() => expect(rxApi.listPrescriptionsByRegistration).toHaveBeenCalledWith('60001'))
    const second = station.loadByRegistration('60002')
    await vi.waitFor(() => expect(rxApi.listPrescriptionsByRegistration).toHaveBeenCalledWith('60002'))
    gateB.resolve()
    await second
    expect(station.prescriptions.value[0]?.registrationId).toBe('60002')
    gateA.resolve()
    await first
    expect(station.prescriptions.value[0]?.registrationId).toBe('60002')

    const late = station.loadByRegistration('60003')
    // 切换挂号立即清空旧挂号列表，不等待新请求返回
    expect(station.prescriptions.value).toEqual([])
    await vi.waitFor(() => expect(rxApi.listPrescriptionsByRegistration).toHaveBeenCalledWith('60003'))
    station.dispose()
    gateC.resolve()
    await late
    expect(station.prescriptions.value).toEqual([])
    expect(station.loading.value).toBe(false)

    // 切换挂号期间旧开方结果不得污染新挂号列表/警告横幅
    const gateCreate = deferred<PrescriptionView>()
    vi.spyOn(rxApi, 'createPrescription').mockImplementationOnce(() => gateCreate.promise)
    const rx = useOutpatientPrescription()
    await rx.loadByRegistration('60001')
    const oldCreate = rx.createPrescription('60001', {
      diagnosis: '急性支气管炎',
      items: [{ drugId: '5', drugUsage: '每日3次', drugNumber: 1 }],
    })
    await vi.waitFor(() => expect(rxApi.createPrescription).toHaveBeenCalledTimes(1))
    await rx.loadByRegistration('60002')
    gateCreate.resolve(prescriptionOf('rx-new', '60001', {
      interactionUnchecked: true,
      interactionWarnings: [{ drugId: '5', relatedDrugId: '6', severity: 'UNKNOWN', message: '需人工核查' }],
    }))
    await oldCreate
    expect(rx.prescriptions.value[0]?.registrationId).toBe('60002')
    expect(rx.lastInteractionUnchecked.value).toBe(false)
    expect(rx.lastInteractionWarnings.value).toEqual([])

    // 同上下文开方成功显式同步 unchecked 与 warnings
    vi.spyOn(rxApi, 'createPrescription').mockResolvedValueOnce(prescriptionOf('rx-ok', '60002', {
      interactionUnchecked: true,
      interactionWarnings: [{ drugId: '7', relatedDrugId: '8', severity: 'HIGH', message: '出血风险' }],
    }))
    const created = await rx.createPrescription('60002', {
      diagnosis: '房颤',
      items: [{ drugId: '7', drugUsage: '每日1次', drugNumber: 1 }],
    })
    expect(created.interactionUnchecked).toBe(true)
    expect(rx.lastInteractionUnchecked.value).toBe(true)
    expect(rx.lastInteractionWarnings.value).toHaveLength(1)
    expect(rx.canOperatePrescription('CONFIRMED')).toBe(true)
    expect(rx.canOperatePrescription('LEGACY')).toBe(false)
    expect(rx.canOperatePrescription('CANCELLED')).toBe(false)
    expect(rx.canOperatePrescription('DISPENSED')).toBe(false)
  })

  it('useOutpatientPrescription.loadDetail clears previous last* state and resetContext clears registration state', async () => {
    vi.spyOn(rxApi, 'listPrescriptionsByRegistration').mockResolvedValue([
      prescriptionOf('rx-1', '60001'),
      prescriptionOf('rx-2', '60001', { prescriptionNo: 'CF-rx-2' }),
    ])
    vi.spyOn(rxApi, 'getPrescription').mockImplementation(async (prescriptionId) =>
      prescriptionOf(prescriptionId, '60001', { prescriptionNo: `CF-${prescriptionId}` }))
    vi.spyOn(rxApi, 'createPrescription').mockResolvedValue(prescriptionOf('rx-3', '60001', {
      prescriptionNo: 'CF-rx-3',
      interactionUnchecked: true,
      interactionWarnings: [{ drugId: '5', relatedDrugId: '6', severity: 'HIGH', message: '出血风险' }],
    }))
    vi.spyOn(rxApi, 'archivePrescriptionEmr').mockImplementation(async (prescriptionId) =>
      archiveViewOf(prescriptionId, '60001'))
    vi.spyOn(rxApi, 'checkInPrescription').mockImplementation(async (prescriptionNo) => {
      const id = prescriptionNo.replace(/^CF-/, '')
      return pharmacyCheckInOf(id, prescriptionNo)
    })

    const station = useOutpatientPrescription()
    await station.loadByRegistration('60001')
    await station.createPrescription('60001', {
      items: [{ drugId: '5', drugUsage: '每日3次', drugNumber: 1 }],
    })
    await station.archiveEmr('rx-3')
    await station.checkIn('CF-rx-3')
    expect(station.lastArchive.value?.archiveId).toBe('arc-rx-3')
    expect(station.lastCheckIn.value?.prescriptionId).toBe('rx-3')
    expect(station.lastInteractionUnchecked.value).toBe(true)
    expect(station.lastInteractionWarnings.value).toHaveLength(1)

    await station.loadDetail('rx-2')
    expect(station.currentPrescription.value?.prescriptionId).toBe('rx-2')
    expect(station.lastArchive.value).toBeNull()
    expect(station.lastCheckIn.value).toBeNull()
    expect(station.lastInteractionUnchecked.value).toBe(false)
    expect(station.lastInteractionWarnings.value).toEqual([])

    // 重新填充后 resetContext 清零所有挂号上下文与错误态
    await station.createPrescription('60001', {
      items: [{ drugId: '5', drugUsage: '每日3次', drugNumber: 1 }],
    })
    await station.archiveEmr('rx-2')
    await station.checkIn('CF-rx-2')
    vi.spyOn(rxApi, 'cancelPrescription').mockRejectedValueOnce(
      apiError(InpatientErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE, '外部依赖不可用'),
    )
    await expect(station.cancel('rx-2', { version: 0 })).rejects.toThrow('外部依赖不可用')
    expect(station.lastArchive.value).not.toBeNull()
    expect(station.lastCheckIn.value).not.toBeNull()
    expect(station.lastInteractionUnchecked.value).toBe(true)
    expect(station.errorMessage.value).toContain('外部依赖不可用')

    station.resetContext()
    expect(station.prescriptions.value).toEqual([])
    expect(station.currentPrescription.value).toBeNull()
    expect(station.lastArchive.value).toBeNull()
    expect(station.lastCheckIn.value).toBeNull()
    expect(station.lastInteractionUnchecked.value).toBe(false)
    expect(station.lastInteractionWarnings.value).toEqual([])
    expect(station.errorMessage.value).toBe('')
  })

  it('panel helpers reset payerUserId on patient switch and guard stale visit-date display', () => {
    const initial = createPayerUserIdState('10001')
    expect(initial).toEqual({ payerUserId: '10001', manuallyEdited: false })
    const manual = markPayerManuallyEdited({ payerUserId: '10001-代付', manuallyEdited: false })
    expect(manual.manuallyEdited).toBe(true)
    expect(payerUserIdForPatientChange('10001', '10001', manual)).toEqual({
      payerUserId: '10001-代付',
      manuallyEdited: true,
    })
    expect(payerUserIdForPatientChange('10001', '10002', manual)).toEqual({
      payerUserId: '10002',
      manuallyEdited: false,
    })
    expect(payerUserIdForPatientChange('10001', '10001', {
      payerUserId: '10000',
      manuallyEdited: false,
    })).toEqual({
      payerUserId: '10001',
      manuallyEdited: false,
    })
    const staleCall = callView('60001', '2026-12-21')
    expect(visibleCurrentCall(null, staleCall, '2026-12-22')).toBeNull()
    expect(visibleCurrentCall(null, staleCall, '2026-12-21')?.registrationId).toBe('60001')
    expect(callResultMatchesVisitDate(staleCall, '2026-12-22')).toBe(false)
    expect(callResultMatchesVisitDate(staleCall, '2026-12-21')).toBe(true)
  })

  it('all four new API modules stay on relative paths when VITE_API_BASE_URL baseURL is customized', async () => {
    const customBase = 'https://gateway.example/clinical'
    http.defaults.baseURL = customBase
    const captured: Array<{ method: string; url: string; fullUrl: string; key?: string }> = []
    http.defaults.adapter = async (config) => {
      const method = (config.method ?? 'get').toUpperCase()
      const rawUrl = config.url ?? ''
      const headers = config.headers as unknown as Record<string, unknown> | undefined
      const key = typeof headers?.['Idempotency-Key'] === 'string'
        ? headers['Idempotency-Key']
        : undefined
      captured.push({ method, url: rawUrl, fullUrl: fullUrlOf(customBase, rawUrl), key })
      return okEnvelope(config, {})
    }

    await allergyApi.reviewAllergy(
      '10001',
      { version: 0, decision: 'NONE_KNOWN', purpose: 'OUTPATIENT', registrationId: '60001' },
      'patch-relative-key',
    )
    await callApi.getOutpatientCallQueue('2026-12-22')
    await examApi.getExamOrder('7001')
    await rxApi.listPrescriptionsByRegistration('60001')

    expect(captured).toHaveLength(4)
    for (const request of captured) {
      expect(request.url.startsWith('http')).toBe(false)
      expect(request.url).not.toContain('/api/inpatient/v1')
      expect(request.fullUrl.startsWith(customBase + '/')).toBe(true)
    }
    expect(captured[0]).toMatchObject({
      method: 'PATCH',
      url: '/patients/10001/allergies/review',
      key: 'patch-relative-key',
    })
    expect(captured[1].url).toBe('/outpatient-visits/call-queue')
    expect(captured[2].url).toBe('/exam-orders/7001')
    expect(captured[3].url).toBe('/outpatient-visits/60001/prescriptions')
  })
})
