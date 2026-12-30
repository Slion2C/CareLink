import { apiGet, apiPost } from './client'

export interface InteractionWarning {
  drugId: string
  relatedDrugId: string | null
  severity: string
  message: string
}

export interface CreatePrescriptionItem {
  drugId: string
  drugUsage: string
  drugNumber: number
}

export interface CreatePrescriptionRequest {
  diagnosis?: string | null
  examOrderId?: string | null
  previousPrescriptionNo?: string | null
  items: CreatePrescriptionItem[]
}

export interface CancelPrescriptionRequest {
  version?: number | null
  reason?: string | null
}

export interface PrescriptionItemView {
  prescriptionItemId: string
  drugId: string
  drugName: string
  drugUsage: string
  drugNumber: number
  drugPrice: number
  amount: number
}

export interface PrescriptionView {
  prescriptionId: string
  prescriptionNo: string
  registrationId: string
  patientId: string
  doctorId: string
  departmentId: string
  diagnosis: string | null
  examOrderId: string | null
  previousPrescriptionNo: string | null
  pharmacyStatus: string
  payOrderNo: string | null
  payStatus: string | null
  payerUserId: string | null
  refundNo: string | null
  shortages: unknown | null
  checkInTime: string | null
  callTime: string | null
  arriveTime: string | null
  reviewResult: string | null
  reviewRemark: string | null
  returnReason: string | null
  pharmacistId: string | null
  dispensedAt: string | null
  createdAt: string | null
  updatedAt: string | null
  version: number
  totalAmount: number
  interactionUnchecked: boolean
  interactionWarnings: InteractionWarning[]
  assistantMessage?: string | null
  items: PrescriptionItemView[]
}

export interface PharmacyCheckInView {
  prescriptionId: string
  prescriptionNo: string
  registrationId: string
  patientId: string
  checkInStatus: string
  checkedInAt: string | null
  pharmacyStatus: string
}

export interface ArchivePrescriptionEmrView {
  prescriptionId: string
  registrationId: string
  recordId: string
  versionId: string
  archiveId: string
  archiveNo: string
  fileId: string | null
  status: string
  archivedAt: string | null
}

export interface DrugCatalogItem {
  drugId: string
  drugName: string
  drugFormat: string | null
  drugPrice: number
  stockQuantity: number | null
  substituteGroup: string | null
  enabled: boolean
}

export function fetchDrugCatalog(keyword?: string): Promise<DrugCatalogItem[]> {
  const kw = keyword?.trim()
  return apiGet<DrugCatalogItem[]>('/prescriptions/drugs', {
    params: kw ? { keyword: kw } : undefined,
  })
}

export function createPrescription(
  registrationId: string,
  body: CreatePrescriptionRequest,
  idempotencyKey?: string,
): Promise<PrescriptionView> {
  return apiPost<PrescriptionView>(`/outpatient-visits/${registrationId}/prescriptions`, body, idempotencyKey)
}

export function getPrescription(prescriptionId: string): Promise<PrescriptionView> {
  return apiGet<PrescriptionView>(`/prescriptions/${prescriptionId}`)
}

export function listPrescriptionsByRegistration(registrationId: string): Promise<PrescriptionView[]> {
  return apiGet<PrescriptionView[]>(`/outpatient-visits/${registrationId}/prescriptions`)
}

export function cancelPrescription(
  prescriptionId: string,
  body: CancelPrescriptionRequest,
  idempotencyKey?: string,
): Promise<PrescriptionView> {
  return apiPost<PrescriptionView>(`/prescriptions/${prescriptionId}/cancel`, body, idempotencyKey)
}

export function archivePrescriptionEmr(
  prescriptionId: string,
  idempotencyKey?: string,
): Promise<ArchivePrescriptionEmrView> {
  return apiPost<ArchivePrescriptionEmrView>(`/prescriptions/${prescriptionId}/archive-emr`, {}, idempotencyKey)
}

export function checkInPrescription(
  prescriptionNo: string,
  idempotencyKey?: string,
): Promise<PharmacyCheckInView> {
  return apiPost<PharmacyCheckInView>(`/prescriptions/${prescriptionNo}/check-in`, {}, idempotencyKey)
}
