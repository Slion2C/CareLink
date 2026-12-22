import type { OutpatientCallView } from '@/api/outpatientCall'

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
  if (lastCall && activeVisitDate && lastCall.visitDate === activeVisitDate) {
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
