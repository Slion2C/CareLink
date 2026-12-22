import { getCurrentInstance, onUnmounted, ref } from 'vue'
import * as callApi from '../api/outpatientCall'
import type {
  OutpatientCallQueueView,
  OutpatientCallView,
  OutpatientCheckInView,
} from '../api/outpatientCall'
import {
  asyncScopeAllows,
  createAsyncScope,
  disposeAsyncScope,
  nextAsyncToken,
  toErrorMessage,
} from './clinicalAsync'
import { emptyWriteKey, resetWriteKey, stableWriteKey, type WriteKeyBag } from '../utils/stableWriteKey'

function localDateString(): string {
  const now = new Date()
  const year = now.getFullYear()
  const month = String(now.getMonth() + 1).padStart(2, '0')
  const day = String(now.getDate()).padStart(2, '0')
  return `${year}-${month}-${day}`
}

export function useOutpatientCall() {
  const queue = ref<OutpatientCallQueueView | null>(null)
  const lastCall = ref<OutpatientCallView | null>(null)
  const lastCheckIn = ref<OutpatientCheckInView | null>(null)
  const loading = ref(false)
  const submitting = ref(false)
  const errorMessage = ref('')
  const activeVisitDate = ref('')

  const scope = createAsyncScope()
  const writeScope = createAsyncScope()
  const checkInBag: WriteKeyBag = emptyWriteKey()
  const callNextBag: WriteKeyBag = emptyWriteKey()
  const callPatientBag: WriteKeyBag = emptyWriteKey()
  const skipBag: WriteKeyBag = emptyWriteKey()
  let writeSeq = 0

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
    const waiting = queue.value.waiting.filter((row) => row.registrationId !== call.registrationId)
    let currentCall = queue.value.currentCall
    if (call.status === 'IN_PROGRESS') {
      currentCall = call
    } else if (call.status === 'SKIPPED' && currentCall?.registrationId === call.registrationId) {
      currentCall = null
    }
    queue.value = {
      ...queue.value,
      currentCall,
      waiting,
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
      const view = await callApi.getOutpatientCallQueue(date)
      if (!asyncScopeAllows(scope, token, activeVisitDate.value === date)) {
        return null
      }
      queue.value = view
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

  return {
    queue,
    lastCall,
    lastCheckIn,
    loading,
    submitting,
    errorMessage,
    activeVisitDate,
    loadQueue,
    checkIn,
    callNext,
    callPatient,
    skipPatient,
    dispose,
  }
}

export type OutpatientCallStation = ReturnType<typeof useOutpatientCall>
