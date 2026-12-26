import { getCurrentInstance, onUnmounted, ref } from 'vue'
import * as callApi from '../api/outpatientCall'
import type {
  OutpatientCallQueueView,
  OutpatientCallView,
  OutpatientCheckInView,
} from '../api/outpatientCall'
import { completeMockOutpatientVisit } from '../api/demoMock'
import { ApiError } from '../api/client'
import { InpatientErrorCode } from '../types/api'
import {
  asyncScopeAllows,
  createAsyncScope,
  disposeAsyncScope,
  nextAsyncToken,
  toErrorMessage,
} from './clinicalAsync'
import { emptyWriteKey, resetWriteKey, stableWriteKey, type WriteKeyBag } from '../utils/stableWriteKey'
import { addDaysToDateString, todayInShanghai } from '../utils/labels'

const ARRIVAL_STORAGE_KEY = 'carelink.outpatient.arrived.v1'
let memoryArrivedRaw: string | null = null

function readArrivalStorage(): string | null {
  try {
    if (typeof window !== 'undefined' && window.sessionStorage) {
      return window.sessionStorage.getItem(ARRIVAL_STORAGE_KEY)
    }
  } catch {
    // ignore storage access failure
  }
  try {
    const storage = (globalThis as { sessionStorage?: Storage }).sessionStorage
    if (storage) {
      return storage.getItem(ARRIVAL_STORAGE_KEY)
    }
  } catch {
    // ignore storage access failure
  }
  return memoryArrivedRaw
}

function writeArrivalStorage(value: string): void {
  try {
    if (typeof window !== 'undefined' && window.sessionStorage) {
      window.sessionStorage.setItem(ARRIVAL_STORAGE_KEY, value)
      return
    }
  } catch {
    // ignore storage access failure, fall through
  }
  try {
    const storage = (globalThis as { sessionStorage?: Storage }).sessionStorage
    if (storage) {
      storage.setItem(ARRIVAL_STORAGE_KEY, value)
      return
    }
  } catch {
    // ignore storage access failure, fall through
  }
  memoryArrivedRaw = value
}

function loadArrivedMap(): Record<string, string> {
  try {
    const raw = readArrivalStorage()
    if (!raw) {
      return {}
    }
    const parsed = JSON.parse(raw) as unknown
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return {}
    }
    const result: Record<string, string> = {}
    for (const [key, value] of Object.entries(parsed as Record<string, unknown>)) {
      if (key && typeof value === 'string' && value) {
        result[key] = value
      }
    }
    return result
  } catch {
    return {}
  }
}

function isMockCompleteAvailable(): boolean {
  try {
    return Boolean(import.meta.env.DEV || import.meta.env.MODE === 'test' || import.meta.env.VITEST)
  } catch {
    return false
  }
}

function isNotFoundError(error: unknown): boolean {
  if (error instanceof ApiError) {
    return error.code === InpatientErrorCode.NOT_FOUND
      || error.code === 404
      || /404/.test(error.message)
  }
  return error instanceof Error && /404/.test(error.message)
}

function arrivalKeyOf(
  doctorId: string | null | undefined,
  visitDate: string | null | undefined,
  registrationId: string,
): string {
  return `${(doctorId ?? '').trim()}::${(visitDate ?? '').trim()}::${registrationId.trim()}`
}

function callArrivalKey(call: OutpatientCallView): string {
  return arrivalKeyOf(call.doctorId, call.visitDate, call.registrationId)
}

function localDateString(): string {
  return todayInShanghai()
}

export interface QueuePatientOption {
  value: string
  label: string
  registrationId: string
}

/** 今日候诊队列患者选项（姓名+排队号+挂号单），供患者选择器替代手输患者编号。 */
export async function loadQueuePatientOptions(): Promise<QueuePatientOption[]> {
  try {
    const queue = await callApi.getOutpatientCallQueue()
    const rows = [queue.currentCall, ...(queue.waiting ?? []), ...(queue.skipped ?? [])]
      .filter((row): row is NonNullable<typeof row> => Boolean(row))
    const map = new Map<string, QueuePatientOption>()
    for (const row of rows) {
      map.set(row.patientId, {
        value: row.patientId,
        label: `${row.patientName?.trim() || '患者'} · 排队号 #${row.queueNo ?? '—'} · 挂号单 ${row.registrationId}`,
        registrationId: row.registrationId,
      })
    }
    return [...map.values()]
  } catch {
    return []
  }
}

export function useOutpatientCall() {
  const queue = ref<OutpatientCallQueueView | null>(null)
  const lastCall = ref<OutpatientCallView | null>(null)
  const lastCheckIn = ref<OutpatientCheckInView | null>(null)
  const loading = ref(false)
  const submitting = ref(false)
  const errorMessage = ref('')
  const activeVisitDate = ref('')
  const arrivedMap = ref<Record<string, string>>(loadArrivedMap())

  const scope = createAsyncScope()
  const writeScope = createAsyncScope()
  const checkInBag: WriteKeyBag = emptyWriteKey()
  const callNextBag: WriteKeyBag = emptyWriteKey()
  const callPatientBag: WriteKeyBag = emptyWriteKey()
  const skipBag: WriteKeyBag = emptyWriteKey()
  const restoreBag: WriteKeyBag = emptyWriteKey()
  const arrivalBag: WriteKeyBag = emptyWriteKey()
  let writeSeq = 0

  function persistArrivedMap() {
    try {
      writeArrivalStorage(JSON.stringify(arrivedMap.value))
    } catch {
      // ignore storage access failure
    }
  }

  function isCallArrived(call: OutpatientCallView | null | undefined): boolean {
    if (!call || call.status !== 'IN_PROGRESS') {
      return false
    }
    // 服务端落库的 arrivedAt 为准（重登录恢复），本地标记仅作降级缓存
    if (call.arrivedAt) {
      return true
    }
    const key = callArrivalKey(call)
    return Boolean(key && arrivedMap.value[key])
  }

  function arrivalTimeOf(call: OutpatientCallView | null | undefined): string | null {
    if (!call) {
      return null
    }
    return call.arrivedAt ?? arrivedMap.value[callArrivalKey(call)] ?? null
  }

  /**
   * 确认到诊：先乐观写本地标记即时反馈，再调服务端落库（N-08）；
   * 服务端 arrivedAt 回填队列与本地标记，重登录经 loadQueue 恢复。
   * 服务端保存失败时保留本地标记降级并记 errorMessage，不阻断接诊。
   */
  async function confirmArrival(
    call: OutpatientCallView | null | undefined,
  ): Promise<string | null> {
    if (!call || call.status !== 'IN_PROGRESS') {
      return null
    }
    const activeDate = activeVisitDate.value.trim()
    const callDate = (call.visitDate ?? '').trim()
    if (activeDate && callDate !== activeDate) {
      return null
    }
    const key = callArrivalKey(call)
    const existing = call.arrivedAt ?? arrivedMap.value[key]
    const arrivedAt = existing ?? new Date().toISOString()
    if (!existing) {
      arrivedMap.value = { ...arrivedMap.value, [key]: arrivedAt }
      persistArrivedMap()
    }
    if (call.arrivedAt) {
      return call.arrivedAt
    }
    try {
      const writeKey = stableWriteKey(arrivalBag, {
        action: 'confirmArrival',
        registrationId: call.registrationId,
        visitDate: callDate,
      })
      const view = await callApi.confirmArrivalOutpatient(call.registrationId, writeKey)
      resetWriteKey(arrivalBag)
      const serverArrivedAt = view.arrivedAt ?? arrivedAt
      arrivedMap.value = { ...arrivedMap.value, [key]: serverArrivedAt }
      persistArrivedMap()
      if (queue.value?.currentCall?.registrationId === view.registrationId) {
        queue.value = { ...queue.value, currentCall: view }
      }
      if (lastCall.value?.registrationId === view.registrationId) {
        lastCall.value = view
      }
      return serverArrivedAt
    } catch (error) {
      errorMessage.value = toErrorMessage(error, '到诊确认保存失败，已本地记录')
      return arrivedAt
    }
  }

  function clearArrival(
    callOrRegId: OutpatientCallView | string | null | undefined,
    visitDate?: string | null,
    doctorId?: string | null,
  ): void {
    if (!callOrRegId) {
      return
    }
    const next = { ...arrivedMap.value }
    let changed = false
    if (typeof callOrRegId === 'string') {
      const regId = callOrRegId.trim()
      if (!regId) {
        return
      }
      const date = (visitDate ?? '').trim()
      const doctor = (doctorId ?? '').trim()
      for (const key of Object.keys(next)) {
        const [docPart, datePart, regPart] = key.split('::')
        if (regPart !== regId) continue
        if (date && datePart !== date) continue
        if (doctor && docPart !== doctor) continue
        delete next[key]
        changed = true
      }
    } else {
      const key = callArrivalKey(callOrRegId)
      if (Object.prototype.hasOwnProperty.call(next, key)) {
        delete next[key]
        changed = true
      }
    }
    if (changed) {
      arrivedMap.value = next
      persistArrivedMap()
    }
  }

  function pruneArrivals(view: OutpatientCallQueueView) {
    const doctor = (view.doctorId ?? '').trim()
    const date = (view.visitDate ?? '').trim()
    if (!doctor || !date) {
      return
    }
    const keepReg = (view.currentCall?.registrationId ?? '').trim()
    const next = { ...arrivedMap.value }
    let changed = false
    for (const key of Object.keys(next)) {
      const [docPart, datePart, regPart] = key.split('::')
      if (docPart === doctor && datePart === date && regPart !== keepReg) {
        delete next[key]
        changed = true
      }
    }
    if (changed) {
      arrivedMap.value = next
      persistArrivedMap()
    }
  }

  if (getCurrentInstance()) {
    onUnmounted(() => dispose())
  }

  function dispose() {
    disposeAsyncScope(scope)
    disposeAsyncScope(writeScope)
    loading.value = false
    submitting.value = false
    writeSeq += 1
  }

  function resolveDate(visitDate?: string | null): string {
    const requested = (visitDate ?? '').trim()
    if (requested) {
      return requested
    }
    if (activeVisitDate.value.trim()) {
      return activeVisitDate.value.trim()
    }
    return localDateString()
  }

  function stillCurrent(date: string, token: number): boolean {
    return asyncScopeAllows(writeScope, token, activeVisitDate.value === date)
  }

  function applyCallToQueue(call: OutpatientCallView, date: string) {
    if (!queue.value || queue.value.visitDate !== date) {
      return
    }
    let waiting = queue.value.waiting.filter((row) => row.registrationId !== call.registrationId)
    let skipped = (queue.value.skipped ?? []).filter((row) => row.registrationId !== call.registrationId)
    let currentCall = queue.value.currentCall
    if (call.status === 'IN_PROGRESS') {
      currentCall = call
    } else if (call.status === 'SKIPPED') {
      if (currentCall?.registrationId === call.registrationId) {
        currentCall = null
      }
      skipped = [...skipped, call]
    } else if (call.status === 'CHECKED_IN') {
      waiting = [...waiting, call].sort((a, b) => (a.queueNo ?? Number.MAX_SAFE_INTEGER) - (b.queueNo ?? Number.MAX_SAFE_INTEGER))
    }
    queue.value = {
      ...queue.value,
      currentCall,
      waiting,
      skipped,
    }
  }

  async function loadQueue(visitDate?: string | null): Promise<OutpatientCallQueueView | null> {
    const date = resolveDate(visitDate)
    const previousDate = activeVisitDate.value
    if (previousDate !== date) {
      lastCall.value = null
      lastCheckIn.value = null
      nextAsyncToken(writeScope)
    }
    activeVisitDate.value = date
    const token = nextAsyncToken(scope)
    loading.value = true
    errorMessage.value = ''
    try {
      let view = await callApi.getOutpatientCallQueue(date)
      // 演示数据跨日回退：今日队列为空且未指定日期时，回退最近一天有数据的队列
      if (date === localDateString() && !view.currentCall && view.waiting.length === 0) {
        for (let back = 1; back <= 3; back++) {
          const prev = addDaysToDateString(date, -back)
          const prevView = await callApi.getOutpatientCallQueue(prev).catch(() => null)
          if (prevView && (prevView.currentCall || prevView.waiting.length > 0)) {
            view = prevView
            activeVisitDate.value = prev
            break
          }
        }
      }
      if (!asyncScopeAllows(scope, token, activeVisitDate.value === date)) {
        return null
      }
      queue.value = view
      // 重登录恢复：服务端当前叫号已到诊时回填本地标记
      if (view.currentCall?.arrivedAt) {
        const key = callArrivalKey(view.currentCall)
        if (arrivedMap.value[key] !== view.currentCall.arrivedAt) {
          arrivedMap.value = { ...arrivedMap.value, [key]: view.currentCall.arrivedAt }
          persistArrivedMap()
        }
      }
      pruneArrivals(view)
      if (lastCall.value && lastCall.value.visitDate === view.visitDate) {
        const currentReg = view.currentCall?.registrationId
        const inSkipped = (view.skipped ?? []).some((row) => row.registrationId === lastCall.value?.registrationId)
        if ((!currentReg || lastCall.value.registrationId !== currentReg) && !inSkipped) {
          lastCall.value = null
        }
      }
      return view
    } catch (error) {
      if (asyncScopeAllows(scope, token, activeVisitDate.value === date)) {
        queue.value = null
        errorMessage.value = toErrorMessage(error, '候诊队列加载失败')
      }
      throw error
    } finally {
      if (asyncScopeAllows(scope, token, activeVisitDate.value === date)) {
        loading.value = false
      }
    }
  }

  async function checkIn(registrationId: string): Promise<OutpatientCheckInView> {
    const regId = registrationId.trim()
    const contextDate = activeVisitDate.value
    const writeId = ++writeSeq
    const token = nextAsyncToken(writeScope)
    const key = stableWriteKey(checkInBag, { action: 'checkIn', registrationId: regId, visitDate: contextDate })
    submitting.value = true
    errorMessage.value = ''
    try {
      const view = await callApi.checkInOutpatientVisit(regId, key)
      resetWriteKey(checkInBag)
      if (stillCurrent(contextDate, token)) {
        if (!activeVisitDate.value.trim() && view.visitDate) {
          activeVisitDate.value = view.visitDate
        }
        lastCheckIn.value = view
        if (queue.value && queue.value.visitDate === view.visitDate) {
          const exists = queue.value.waiting.some((row) => row.registrationId === view.registrationId)
          if (!exists) {
            queue.value = {
              ...queue.value,
              waiting: [
                ...queue.value.waiting,
                {
                  registrationId: view.registrationId,
                  patientId: view.patientId,
                  doctorId: view.doctorId,
                  departmentId: view.departmentId,
                  visitDate: view.visitDate,
                  queueNo: view.queueNo,
                  status: view.status,
                  calledAt: null,
                  calledBy: null,
                  callCount: 0,
                  skipReason: null,
                },
              ],
            }
          }
        }
      }
      return view
    } catch (error) {
      if (stillCurrent(contextDate, token)) {
        errorMessage.value = toErrorMessage(error, '门诊签到失败')
      }
      throw error
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  async function callNext(visitDate?: string | null): Promise<OutpatientCallView | null> {
    const date = resolveDate(visitDate)
    const previousDate = activeVisitDate.value
    if (previousDate !== date) {
      lastCall.value = null
      lastCheckIn.value = null
    }
    activeVisitDate.value = date
    const writeId = ++writeSeq
    const token = nextAsyncToken(writeScope)
    const key = stableWriteKey(callNextBag, { action: 'callNext', visitDate: date })
    submitting.value = true
    errorMessage.value = ''
    try {
      const view = await callApi.callNextOutpatient(date, key)
      resetWriteKey(callNextBag)
      if (stillCurrent(date, token) && view) {
        lastCall.value = view
        if (view.callCount <= 1) {
          clearArrival(view)
        }
        applyCallToQueue(view, date)
      }
      return view
    } catch (error) {
      if (stillCurrent(date, token)) {
        errorMessage.value = toErrorMessage(error, '叫号失败')
      }
      throw error
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  async function callPatient(registrationId: string): Promise<OutpatientCallView> {
    const regId = registrationId.trim()
    const contextDate = activeVisitDate.value
    const writeId = ++writeSeq
    const token = nextAsyncToken(writeScope)
    const key = stableWriteKey(callPatientBag, {
      action: 'callPatient',
      registrationId: regId,
      visitDate: contextDate,
    })
    submitting.value = true
    errorMessage.value = ''
    try {
      const view = await callApi.callOutpatientPatient(regId, key)
      resetWriteKey(callPatientBag)
      if (stillCurrent(contextDate, token)) {
        lastCall.value = view
        if (view.callCount <= 1) {
          clearArrival(view)
        }
        applyCallToQueue(view, view.visitDate || contextDate)
      }
      return view
    } catch (error) {
      if (stillCurrent(contextDate, token)) {
        errorMessage.value = toErrorMessage(error, '指定患者叫号失败')
      }
      throw error
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  async function skipPatient(registrationId: string, reason?: string | null): Promise<OutpatientCallView> {
    const regId = registrationId.trim()
    const cleanReason = (reason ?? '').trim()
    const contextDate = activeVisitDate.value
    const writeId = ++writeSeq
    const token = nextAsyncToken(writeScope)
    const key = stableWriteKey(skipBag, {
      action: 'skipPatient',
      registrationId: regId,
      reason: cleanReason,
      visitDate: contextDate,
    })
    submitting.value = true
    errorMessage.value = ''
    try {
      const view = await callApi.skipOutpatientPatient(regId, cleanReason || null, key)
      resetWriteKey(skipBag)
      if (stillCurrent(contextDate, token)) {
        lastCall.value = view
        clearArrival(view)
        applyCallToQueue(view, view.visitDate || contextDate)
      }
      return view
    } catch (error) {
      if (stillCurrent(contextDate, token)) {
        errorMessage.value = toErrorMessage(error, '过号跳过失败')
      }
      throw error
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  async function restoreSkipped(registrationId: string): Promise<OutpatientCallView> {
    const regId = registrationId.trim()
    const contextDate = activeVisitDate.value
    const writeId = ++writeSeq
    const token = nextAsyncToken(writeScope)
    const key = stableWriteKey(restoreBag, {
      action: 'restoreSkipped',
      registrationId: regId,
      visitDate: contextDate,
    })
    submitting.value = true
    errorMessage.value = ''
    try {
      const view = await callApi.restoreSkippedOutpatient(regId, key)
      resetWriteKey(restoreBag)
      if (stillCurrent(contextDate, token)) {
        lastCall.value = view
        clearArrival(view)
        applyCallToQueue(view, view.visitDate || contextDate)
      }
      return view
    } catch (error) {
      if (stillCurrent(contextDate, token)) {
        errorMessage.value = toErrorMessage(error, '过号恢复失败')
      }
      throw error
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  async function completeVisit(
    registrationId: string,
    doctorId?: string,
  ): Promise<OutpatientCallView | null> {
    const regId = (registrationId ?? '').trim()
    if (!regId) {
      errorMessage.value = '挂号单编号不能为空'
      return null
    }
    const cleanDoctor = (doctorId ?? '').trim()
    const contextDate = activeVisitDate.value
    const writeId = ++writeSeq
    const token = nextAsyncToken(writeScope)
    submitting.value = true
    errorMessage.value = ''
    try {
      // 优先真实完成接诊接口（N-06，joint 同步 R021）；旧后端/演示沙箱 404 时回退 mock。
      const view = await callApi.completeOutpatientVisit(regId).catch(async (error: unknown) => {
        if (!isNotFoundError(error)) throw error
        return completeMockOutpatientVisit(regId, cleanDoctor ? { doctorId: cleanDoctor } : {})
      })
      clearArrival(view)
      if (cleanDoctor) {
        clearArrival(regId, contextDate, cleanDoctor)
      }
      if (stillCurrent(contextDate, token)) {
        if (lastCall.value?.registrationId === regId) {
          lastCall.value = null
        }
        if (queue.value && (queue.value.visitDate === contextDate || queue.value.visitDate === view.visitDate)) {
          const currentCall = queue.value.currentCall?.registrationId === regId
            ? null
            : queue.value.currentCall
          queue.value = {
            ...queue.value,
            currentCall,
          }
        }
      }
      return view
    } catch (error) {
      if (!isMockCompleteAvailable() && isNotFoundError(error)) {
        if (stillCurrent(contextDate, token)) {
          errorMessage.value = '当前环境未启用本地联调完成接诊接口，无法结束接诊'
        }
        return null
      }
      if (stillCurrent(contextDate, token)) {
        errorMessage.value = toErrorMessage(error, '完成接诊失败')
      }
      throw error
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  return {
    queue,
    lastCall,
    lastCheckIn,
    loading,
    submitting,
    errorMessage,
    activeVisitDate,
    arrivedMap,
    isCallArrived,
    arrivalTimeOf,
    confirmArrival,
    clearArrival,
    loadQueue,
    checkIn,
    callNext,
    callPatient,
    skipPatient,
    restoreSkipped,
    completeVisit,
    dispose,
  }
}

export type OutpatientCallStation = ReturnType<typeof useOutpatientCall>
