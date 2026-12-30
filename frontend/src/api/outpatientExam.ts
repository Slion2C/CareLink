import { apiGet, apiPost } from './client'

export interface ExamItemCreate {
  medicalTechnologyId: string
  examType: string
  requestInfo: string
  quantity?: number | null
}

export interface ExamOrderCreateRequest {
  clinicalDiagnosis?: string | null
  items: ExamItemCreate[]
}

export interface ExamSubmitRequest {
  version: number
  payerUserId: string
}

export interface ExamCancelRequest {
  version: number
  reason?: string | null
}

export interface ExamRequestView {
  examRequestId: string
  medicalTechnologyId: string
  examType: string
  requestInfo: string
  itemName: string
  itemPrice: number
  quantity: number
  examState: string
  checkInStatus: string
  equipmentId: string | null
  assignReason: string | null
  examResult: string | null
  resultFileId: string | null
  finishTime: string | null
  executorDoctorId: string | null
}

export interface ExamOrderView {
  examOrderId: string
  examOrderNo: string
  registrationId: string
  patientId: string
  doctorId: string
  departmentId: string
  clinicalDiagnosis: string | null
  payOrderNo: string | null
  payStatus: string | null
  payerUserId: string | null
  totalAmount: number
  itemCount: number
  allDone: boolean
  adviceStatus: string
  adviceId?: string | null
  diagnosisAdvice?: string | null
  adviceEvidence?: string | null
  adviceAllergyStatus?: string | null
  cancelState: string
  version: number
  createdAt?: string | null
  updatedAt?: string | null
  items: ExamRequestView[]
}

export interface ExamCheckInView {
  examRequestId: string
  registrationId: string
  checkInStatus: string
  checkedInAt: string | null
  payStatus: string | null
  examState: string
}

export type ExamUnavailableReason =
  | 'ALL_EQUIPMENT_MAINTENANCE'
  | 'NO_EQUIPMENT'
  | 'DISABLED'
  | (string & {})

export interface ExamCatalogItem {
  medicalTechnologyId: string
  techName: string
  techType: string
  techPrice: number
  requiredEquipType: string | null
  departmentId: string | null
  enabled: boolean
  orderable: boolean
  unavailableReason: string | null
}

export interface ExamCatalogPage {
  items: ExamCatalogItem[]
  page: number
  size: number
  total: number
}

export interface ExamCatalogQuery {
  techType?: string
  keyword?: string
  enabled?: boolean
  page?: number
  size?: number
}

export function fetchExamCatalog(query: ExamCatalogQuery = {}): Promise<ExamCatalogPage> {
  return apiGet<ExamCatalogPage>('/exam-orders/catalog', { params: query })
}

export function createExamOrder(
  registrationId: string,
  body: ExamOrderCreateRequest,
  idempotencyKey?: string,
): Promise<ExamOrderView> {
  return apiPost<ExamOrderView>(`/outpatient-visits/${registrationId}/exam-orders`, body, idempotencyKey)
}

export function submitExamOrder(
  examOrderId: string,
  body: ExamSubmitRequest,
  idempotencyKey?: string,
): Promise<ExamOrderView> {
  return apiPost<ExamOrderView>(`/exam-orders/${examOrderId}/submit`, body, idempotencyKey)
}

export function syncExamPayment(
  examOrderId: string,
  idempotencyKey?: string,
): Promise<ExamOrderView> {
  return apiPost<ExamOrderView>(`/exam-orders/${examOrderId}/sync-payment`, {}, idempotencyKey)
}

export function getExamOrder(examOrderId: string): Promise<ExamOrderView> {
  return apiGet<ExamOrderView>(`/exam-orders/${examOrderId}`)
}

/** 按挂号恢复检查单列表（刷新/重登后恢复展示，含缴费状态）。 */
export function listExamOrdersByRegistration(registrationId: string): Promise<ExamOrderView[]> {
  return apiGet<ExamOrderView[]>(`/outpatient-visits/${registrationId}/exam-orders`)
}

export function cancelExamOrder(
  examOrderId: string,
  body: ExamCancelRequest,
  idempotencyKey?: string,
): Promise<ExamOrderView> {
  return apiPost<ExamOrderView>(`/exam-orders/${examOrderId}/cancel`, body, idempotencyKey)
}

export function checkInExamRequest(
  examRequestId: string,
  idempotencyKey?: string,
): Promise<ExamCheckInView> {
  return apiPost<ExamCheckInView>(`/exam-requests/${examRequestId}/check-in`, {}, idempotencyKey)
}
