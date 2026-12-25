import { apiGet, apiPost } from './client'

export interface CriticalValueAlert {
  alertId: string
  alertNo: string
  encounterId: string
  inpatientNo: string
  bedCode: string | null
  sourceType: string
  itemName: string
  valueText: string
  refRange: string | null
  reportedAt: string
  deadlineAt: string
  status: string
  escalated: boolean
  actionNote: string | null
  handledBy: string | null
  handledAt: string | null
  linkedEmrRecordId: string | null
  createdAt: string
  version: number
}

export interface CriticalValueAckRequest {
  actionNote: string
  version: number
}

export interface HandoverItem {
  encounterId: string
  inpatientNo: string
  patientName: string | null
  bedCode: string | null
  situation: string
  background: string
  assessment: string
  recommendation: string
  highRiskFlags: string[]
  pendingTasks: string[]
  alerts: string[]
}

export interface HandoverReport {
  wardId: string
  shiftCode: string
  generatedAt: string
  patientCount: number
  criticalCount: number
  items: HandoverItem[]
}

export interface CriticalValueQuery {
  status?: string
  encounterId?: string
  sourceType?: string
}

export interface HandoverQuery {
  shiftCode?: string
  date?: string
}

/** L-01 病区危急值队列 */
export function listCriticalValues(
  wardId: string,
  params?: CriticalValueQuery,
): Promise<CriticalValueAlert[]> {
  return apiGet<CriticalValueAlert[]>(
    `/wards/${encodeURIComponent(wardId)}/critical-values`,
    { params },
  )
}

/** L-02 签收处置危急值 */
export function ackCriticalValue(
  alertId: string,
  payload: CriticalValueAckRequest,
  idempotencyKey: string,
): Promise<CriticalValueAlert> {
  return apiPost<CriticalValueAlert>(
    `/critical-values/${encodeURIComponent(alertId)}/ack`,
    payload,
    idempotencyKey,
  )
}

/** L-03 SBAR 班次交接班报告 */
export function getHandoverReport(
  wardId: string,
  params?: HandoverQuery,
): Promise<HandoverReport> {
  return apiGet<HandoverReport>(
    `/wards/${encodeURIComponent(wardId)}/handover-report`,
    { params },
  )
}
