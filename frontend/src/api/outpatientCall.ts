import { apiGet, apiPost } from './client'

export interface OutpatientCheckInView {
  registrationId: string
  patientId: string
  doctorId: string
  departmentId: string
  visitDate: string
  queueNo: number | null
  status: string
  checkedInAt: string | null
  patientName?: string | null
}

export interface OutpatientCallView {
  registrationId: string
  patientId: string
  doctorId: string
  departmentId?: string | null
  visitDate: string
  queueNo: number | null
  status: string
  calledAt: string | null
  calledBy: string | null
  callCount: number
  skipReason: string | null
  /** 确认到诊时刻（服务端落库）；重登录经队列恢复，未到诊为 null */
  arrivedAt?: string | null
  patientName?: string | null
}

export interface OutpatientCallQueueView {
  doctorId: string
  visitDate: string
  currentCall: OutpatientCallView | null
  waiting: OutpatientCallView[]
  /** 已过号患者（可恢复候诊，排到队尾） */
  skipped?: OutpatientCallView[]
}

export function checkInOutpatientVisit(
  registrationId: string,
  idempotencyKey?: string,
): Promise<OutpatientCheckInView> {
  return apiPost<OutpatientCheckInView>(`/outpatient-visits/${registrationId}/check-in`, {}, idempotencyKey)
}

/**
 * 患者自助签到（双通道）：带本人 patientId，服务端经本人关系校验放行；
 * 医生代签走 checkInOutpatientVisit 不带 patientId。
 */
export function patientSelfCheckIn(
  registrationId: string,
  patientId: string,
  idempotencyKey?: string,
): Promise<OutpatientCheckInView> {
  return apiPost<OutpatientCheckInView>(
    `/outpatient-visits/${registrationId}/check-in`,
    { patientId },
    idempotencyKey,
  )
}

export function getOutpatientCallQueue(visitDate?: string | null): Promise<OutpatientCallQueueView> {
  return apiGet<OutpatientCallQueueView>('/outpatient-visits/call-queue', {
    params: visitDate ? { visitDate } : {},
  })
}

export function callNextOutpatient(
  visitDate?: string | null,
  idempotencyKey?: string,
): Promise<OutpatientCallView | null> {
  return apiPost<OutpatientCallView | null>(
    '/outpatient-visits/call-next',
    visitDate ? { visitDate } : {},
    idempotencyKey,
  )
}

export function callOutpatientPatient(
  registrationId: string,
  idempotencyKey?: string,
): Promise<OutpatientCallView> {
  return apiPost<OutpatientCallView>(`/outpatient-visits/${registrationId}/call`, {}, idempotencyKey)
}

export function skipOutpatientPatient(
  registrationId: string,
  reason?: string | null,
  idempotencyKey?: string,
): Promise<OutpatientCallView> {
  return apiPost<OutpatientCallView>(
    `/outpatient-visits/${registrationId}/skip`,
    reason ? { reason } : {},
    idempotencyKey,
  )
}

export interface RegistrationSummary {
  registrationId: string
  patientId: string
  doctorId: string
  departmentId: string
  visitDate: string
  status: string
  payerUserId?: string | null
}

export interface PayerAccount {
  patientId: string
  registrationId: string
  payerUserId: string | null
  source: string | null
}

/** 付款账号自动填入：后端按挂号/患者解析，查不到 payerUserId 为空需手填。 */
export function getPayerAccount(registrationId: string, patientId: string): Promise<PayerAccount> {
  return apiGet<PayerAccount>('/outpatient-visits/payer-account', { params: { registrationId, patientId } })
}

export function findTodayRegistrationByPatient(patientId: string): Promise<RegistrationSummary | null> {
  return apiGet<RegistrationSummary | null>('/outpatient-visits/by-patient', { params: { patientId } })
}

/** 过号恢复：回到候诊队列尾部（新排队号），恢复后可叫号。 */
export function restoreSkippedOutpatient(
  registrationId: string,
  idempotencyKey?: string,
): Promise<OutpatientCallView> {
  return apiPost<OutpatientCallView>(`/outpatient-visits/${registrationId}/restore-skipped`, {}, idempotencyKey)
}

export function completeOutpatientVisit(
  registrationId: string,
  idempotencyKey?: string,
): Promise<OutpatientCallView> {
  return apiPost<OutpatientCallView>(`/outpatient-visits/${registrationId}/complete`, {}, idempotencyKey)
}

/** N-08 确认到诊：服务端落库保存到诊时刻，重登录恢复当前叫号与到诊状态。 */
export function confirmArrivalOutpatient(
  registrationId: string,
  idempotencyKey?: string,
): Promise<OutpatientCallView> {
  return apiPost<OutpatientCallView>(
    `/outpatient-visits/${registrationId}/confirm-arrival`,
    {},
    idempotencyKey,
  )
}
