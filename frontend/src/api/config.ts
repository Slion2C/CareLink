import { apiGet, apiPost, apiPut } from './client'

export interface RoomType {
  roomTypeId: string
  typeCode: string
  typeName: string
  bedCount: number
  dailyFee: number
  description?: string | null
  status: string
  sortNo?: number
}

export interface CareLevel {
  careLevelId: string
  levelCode: string
  levelName: string
  levelOrder: number
  dailyFee: number
  description?: string | null
  status: string
  sortNo?: number
}

export interface Ward {
  wardId: string
  wardCode: string
  wardName: string
  departmentId: string
  departmentName?: string | null
  location?: string | null
  genderPolicy: string
  isolationSupported: boolean
  status: string
}

export interface EmrTemplate {
  templateId: string
  code: string
  recordType: string
  name: string
  templateVersion: string
  sectionSchema: Record<string, unknown>
  promptCode?: string | null
  defaultContent?: Record<string, unknown> | null
  status: string
  effectiveFrom?: string | null
  description?: string | null
  createdAt?: string | null
  updatedAt?: string | null
}

export interface PathwayItem {
  itemId?: string
  category: string
  title: string
  description?: string | null
  offsetHours: number
  dueOffsetHours?: number | null
  required: boolean
  condition?: Record<string, unknown> | null
  action?: Record<string, unknown> | null
  sortNo?: number
}

export interface ClinicalPathway {
  pathwayId: string
  code: string
  name: string
  departmentId?: string | null
  diagnosisCode: string
  diagnosisName?: string | null
  pathwayVersion: string
  status: string
  description?: string | null
  effectiveFrom?: string | null
  effectiveTo?: string | null
  items: PathwayItem[]
}

export interface BedLayout {
  bedCode: string
  bedType: string
  status: string
}

export interface RoomLayout {
  roomNo: string
  roomTypeId: string
  floorNo?: string | null
  genderRestriction: string
  isolationLevel: string
  beds: BedLayout[]
}

export interface WardLayout {
  wardId: string
  wardName: string
  rooms: RoomLayout[]
  updatedAt: string
}

export interface BedResource {
  bedId: string
  wardId: string
  roomId: string
  roomNo?: string | null
  bedCode: string
  bedType: string
  status: string
  isAddedBed: boolean
  isLocked?: boolean
  lockReason?: string | null
  currentEncounterId?: string | null
  cleaningUntil?: string | null
  archivedAt?: string | null
  dailyFee?: number | null
  unavailableReason?: string | null
}

export type RoomTypeWrite = Omit<RoomType, 'roomTypeId'>
export type CareLevelWrite = Omit<CareLevel, 'careLevelId'>
export type WardWrite = Omit<Ward, 'wardId' | 'departmentName'>
export type EmrTemplateWrite = Omit<EmrTemplate, 'templateId'>
export type ClinicalPathwayWrite = Omit<ClinicalPathway, 'pathwayId'>

export function fetchRoomTypes(): Promise<RoomType[]> {
  return apiGet<RoomType[]>('/config/room-types')
}

export function createRoomType(body: RoomTypeWrite, idempotencyKey?: string): Promise<RoomType> {
  return apiPost<RoomType>('/config/room-types', body, idempotencyKey)
}

export function updateRoomType(roomTypeId: string, body: RoomTypeWrite, idempotencyKey?: string): Promise<RoomType> {
  return apiPut<RoomType>(`/config/room-types/${roomTypeId}`, body, idempotencyKey)
}

export function fetchCareLevels(): Promise<CareLevel[]> {
  return apiGet<CareLevel[]>('/config/care-levels')
}

export function createCareLevel(body: CareLevelWrite, idempotencyKey?: string): Promise<CareLevel> {
  return apiPost<CareLevel>('/config/care-levels', body, idempotencyKey)
}

export function updateCareLevel(careLevelId: string, body: CareLevelWrite, idempotencyKey?: string): Promise<CareLevel> {
  return apiPut<CareLevel>(`/config/care-levels/${careLevelId}`, body, idempotencyKey)
}

export function fetchWards(query?: { departmentId?: string; status?: string }): Promise<Ward[]> {
  return apiGet<Ward[]>('/wards', { params: query })
}

export function createWard(body: WardWrite, idempotencyKey?: string): Promise<Ward> {
  return apiPost<Ward>('/config/wards', body, idempotencyKey)
}

export function updateWard(wardId: string, body: WardWrite, idempotencyKey?: string): Promise<Ward> {
  return apiPut<Ward>(`/config/wards/${wardId}`, body, idempotencyKey)
}

export function fetchWardBeds(
  wardId: string,
  query?: { status?: string; roomTypeId?: string; bedType?: string },
): Promise<BedResource[]> {
  return apiGet<BedResource[]>(`/wards/${wardId}/beds`, { params: query })
}

export function saveWardLayout(wardId: string, body: { rooms: RoomLayout[] }, idempotencyKey?: string): Promise<WardLayout> {
  return apiPut<WardLayout>(`/config/wards/${wardId}/layout`, body, idempotencyKey)
}

export function fetchEmrTemplates(query?: { recordType?: string; status?: string }): Promise<EmrTemplate[]> {
  return apiGet<EmrTemplate[]>('/config/emr-templates', { params: query })
}

export function createEmrTemplate(body: EmrTemplateWrite, idempotencyKey?: string): Promise<EmrTemplate> {
  return apiPost<EmrTemplate>('/config/emr-templates', body, idempotencyKey)
}

export function updateEmrTemplate(templateId: string, body: EmrTemplateWrite, idempotencyKey?: string): Promise<EmrTemplate> {
  return apiPut<EmrTemplate>(`/config/emr-templates/${templateId}`, body, idempotencyKey)
}

export function fetchClinicalPathways(query?: { diagnosisCode?: string; status?: string }): Promise<ClinicalPathway[]> {
  return apiGet<ClinicalPathway[]>('/config/clinical-pathways', { params: query })
}

export function createClinicalPathway(body: ClinicalPathwayWrite, idempotencyKey?: string): Promise<ClinicalPathway> {
  return apiPost<ClinicalPathway>('/config/clinical-pathways', body, idempotencyKey)
}

export function updateClinicalPathway(
  pathwayId: string,
  body: ClinicalPathwayWrite,
  idempotencyKey?: string,
): Promise<ClinicalPathway> {
  return apiPut<ClinicalPathway>(`/config/clinical-pathways/${pathwayId}`, body, idempotencyKey)
}
