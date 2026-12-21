import { apiGet, apiPost, apiPut } from './client'

export type JsonScope = Record<string, unknown> | unknown[]

export interface WardFloorLayout {
  layoutId: string
  wardId: string
  floorCode: string
  layoutVersion: number
  layout: Record<string, unknown>
  active: boolean
  updatedBy: string | null
  createdAt: string | null
  updatedAt: string | null
}

export interface WardFloorLayoutRequest {
  layout: Record<string, unknown>
  active: boolean
}

export interface NurseZoneRoom {
  roomId: string
  roomNo: string
}

export interface NurseZone {
  zoneId: string
  wardId: string
  zoneCode: string
  zoneName: string
  primaryNurseId: string | null
  primaryNurseName: string | null
  allowSoloHighRisk: boolean
  status: string
  rooms: NurseZoneRoom[]
  createdAt: string | null
  updatedAt: string | null
}

export interface NurseZoneRequest {
  zoneCode: string
  zoneName: string
  primaryNurseId?: string | null
  allowSoloHighRisk: boolean
  status: string
  roomIds: string[]
}

export interface RagKnowledgeDoc {
  docId: string
  docCode: string
  docTitle: string
  sourceType: string
  version: string
  abstractText: string
  departmentScope: string | null
  icdCodes: string[]
  riskTags: string[]
  authorityScore: number
  ownerDept: string
  fileId: string | null
  chromaCollection: string | null
  chunkCount: number
  status: string
  uploadedBy: string | null
  maintainedBy: string | null
  createdAt: string | null
  updatedAt: string | null
}

export interface RagKnowledgeDocRequest {
  docCode: string
  docTitle: string
  sourceType: string
  version: string
  abstractText: string
  departmentScope?: string | null
  icdCodes?: string[] | null
  riskTags?: string[] | null
  authorityScore: number
  ownerDept: string
  fileId?: string | null
  chromaCollection?: string | null
  status: string
}

export interface RagSkill {
  skillId: string
  skillCode: string
  skillName: string
  abstractText: string
  triggerKeywords: string[]
  ragScope: JsonScope
  topK: number
  minScore: number | null
  status: string
  maintainedBy: string | null
  createdAt: string | null
  updatedAt: string | null
}

export interface RagSkillRequest {
  skillCode: string
  skillName: string
  abstractText: string
  triggerKeywords: string[]
  ragScope: JsonScope
  topK?: number | null
  minScore?: number | null
  status: string
}

export interface RagDocFilter {
  sourceType?: string
  status?: string
}

/** I-16 查询病区楼层 CAD 布局历史版本 */
export function listFloorLayouts(wardId: string, floorCode?: string): Promise<WardFloorLayout[]> {
  return apiGet<WardFloorLayout[]>(
    `/config/wards/${encodeURIComponent(wardId)}/floor-layouts`,
    { params: floorCode ? { floorCode } : undefined },
  )
}

/** I-17 保存楼层布局新版本 */
export function saveFloorLayout(
  wardId: string,
  floorCode: string,
  payload: WardFloorLayoutRequest,
  idempotencyKey: string,
): Promise<WardFloorLayout> {
  return apiPut<WardFloorLayout>(
    `/config/wards/${encodeURIComponent(wardId)}/floor-layouts/${encodeURIComponent(floorCode)}`,
    payload,
    idempotencyKey,
  )
}

/** I-18 查询病区责任护士分区 */
export function listNurseZones(wardId: string): Promise<NurseZone[]> {
  return apiGet<NurseZone[]>(
    `/config/wards/${encodeURIComponent(wardId)}/nurse-zones`,
  )
}

/** I-19 创建责任护士分区 */
export function createNurseZone(
  wardId: string,
  payload: NurseZoneRequest,
  idempotencyKey: string,
): Promise<NurseZone> {
  return apiPost<NurseZone>(
    `/config/wards/${encodeURIComponent(wardId)}/nurse-zones`,
    payload,
    idempotencyKey,
  )
}

/** I-20 更新责任护士分区 */
export function updateNurseZone(
  zoneId: string,
  payload: NurseZoneRequest,
  idempotencyKey: string,
): Promise<NurseZone> {
  return apiPut<NurseZone>(
    `/config/nurse-zones/${encodeURIComponent(zoneId)}`,
    payload,
    idempotencyKey,
  )
}

/** I-21 查询 RAG 知识文档 */
export function listRagDocs(filter?: RagDocFilter): Promise<RagKnowledgeDoc[]> {
  return apiGet<RagKnowledgeDoc[]>(
    '/config/rag-docs',
    { params: filter },
  )
}

/** I-22 创建 RAG 知识文档 */
export function createRagDoc(
  payload: RagKnowledgeDocRequest,
  idempotencyKey: string,
): Promise<RagKnowledgeDoc> {
  return apiPost<RagKnowledgeDoc>(
    '/config/rag-docs',
    payload,
    idempotencyKey,
  )
}

/** I-23 更新 RAG 知识文档 */
export function updateRagDoc(
  docId: string,
  payload: RagKnowledgeDocRequest,
  idempotencyKey: string,
): Promise<RagKnowledgeDoc> {
  return apiPut<RagKnowledgeDoc>(
    `/config/rag-docs/${encodeURIComponent(docId)}`,
    payload,
    idempotencyKey,
  )
}

/** I-24 查询 RAG Skill 路由 */
export function listRagSkills(): Promise<RagSkill[]> {
  return apiGet<RagSkill[]>('/config/rag-skills')
}

/** I-25 创建 RAG Skill 路由 */
export function createRagSkill(
  payload: RagSkillRequest,
  idempotencyKey: string,
): Promise<RagSkill> {
  return apiPost<RagSkill>(
    '/config/rag-skills',
    payload,
    idempotencyKey,
  )
}

/** I-26 更新 RAG Skill 路由 */
export function updateRagSkill(
  skillId: string,
  payload: RagSkillRequest,
  idempotencyKey: string,
): Promise<RagSkill> {
  return apiPut<RagSkill>(
    `/config/rag-skills/${encodeURIComponent(skillId)}`,
    payload,
    idempotencyKey,
  )
}
