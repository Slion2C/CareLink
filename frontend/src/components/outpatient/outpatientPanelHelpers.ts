import type { OutpatientCallView } from '@/api/outpatientCall'

export interface CallDisplayPhaseInfo {
  phase: 'CALLING' | 'ARRIVED' | 'CHECKED_IN' | 'SKIPPED' | 'VISITED' | 'WAITING'
  label: string
  tone: 'calling' | 'arrived' | 'wait' | 'skipped' | 'done'
}

export function callDisplayPhase(
  call: OutpatientCallView | null | undefined,
  arrived: boolean,
): CallDisplayPhaseInfo {
  if (call?.status === 'IN_PROGRESS') {
    return arrived
      ? { phase: 'ARRIVED', label: '已到诊', tone: 'arrived' }
      : { phase: 'CALLING', label: '呼叫中', tone: 'calling' }
  }
  if (call?.status === 'CHECKED_IN') {
    return { phase: 'CHECKED_IN', label: '已签到', tone: 'wait' }
  }
  if (call?.status === 'SKIPPED') {
    return { phase: 'SKIPPED', label: '已过号', tone: 'skipped' }
  }
  if (call?.status === 'VISITED') {
    return { phase: 'VISITED', label: '已完成', tone: 'done' }
  }
  return { phase: 'WAITING', label: '候诊中', tone: 'wait' }
}

export function formatArrivalClock(iso: string | null | undefined): string {
  if (!iso || typeof iso !== 'string') {
    return ''
  }
  const parsed = new Date(iso)
  if (Number.isNaN(parsed.getTime())) {
    return ''
  }
  const hours = String(parsed.getHours()).padStart(2, '0')
  const minutes = String(parsed.getMinutes()).padStart(2, '0')
  return `${hours}:${minutes}`
}

export interface PayerUserIdState {
  payerUserId: string
  manuallyEdited: boolean
}

export function createPayerUserIdState(patientId: string): PayerUserIdState {
  return { payerUserId: patientId, manuallyEdited: false }
}

export function markPayerManuallyEdited(state: PayerUserIdState): PayerUserIdState {
  return { ...state, manuallyEdited: true }
}

export function payerUserIdForPatientChange(
  previousPatientId: string,
  nextPatientId: string,
  state: PayerUserIdState,
): PayerUserIdState {
  if (previousPatientId !== nextPatientId) {
    const next = nextPatientId ?? ''
    return { payerUserId: next, manuallyEdited: false }
  }
  return state.manuallyEdited ? state : { ...state, payerUserId: nextPatientId ?? '' }
}

export function visibleCurrentCall(
  queueCurrent: OutpatientCallView | null | undefined,
  lastCall: OutpatientCallView | null | undefined,
  activeVisitDate: string,
): OutpatientCallView | null {
  if (queueCurrent && activeVisitDate && queueCurrent.visitDate === activeVisitDate) {
    return queueCurrent
  }
  // 过号/已恢复候诊的 lastCall 不是当前叫号，避免与已过号区重复展示
  if (lastCall && lastCall.status === 'IN_PROGRESS'
    && activeVisitDate && lastCall.visitDate === activeVisitDate) {
    return lastCall
  }
  return null
}

export function callResultMatchesVisitDate(
  result: { visitDate?: string | null } | null | undefined,
  activeVisitDate: string,
): boolean {
  return Boolean(
    result
      && result.visitDate
      && activeVisitDate
      && result.visitDate === activeVisitDate,
  )
}
