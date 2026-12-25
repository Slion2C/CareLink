import { apiGet, apiPost } from './client'

/**
 * issue #23 护理级别分期评估与按病情服务推荐。
 * 契约（后端并行实现，前端不改字段）：
 * - POST /encounters/{encounterId}/care-level-assessments
 * - GET  /encounters/{encounterId}/care-level-assessments
 * - POST /encounters/{encounterId}/service-recommendations
 * - POST /encounters/{encounterId}/service-recommendations/confirm
 * 护理级别字典复用 config 接口（fetchCareLevels，见 api/config.ts）。
 */

/** 病情分期：初期 / 进展期 / 晚期。 */
export type CareStage = 'EARLY' | 'PROGRESSIVE' | 'LATE'

/** 推荐服务分类：护理 / 治疗 / 监测 / 宣教。 */
export type ServiceCategory = 'NURSING' | 'TREATMENT' | 'MONITORING' | 'EDUCATION'

/** 推荐排序来源：规则（含 AI 同序）/ 智能（AI 顺序与规则不同）/ 无候选。 */
export type RecommendationEngine = 'RULE' | 'HYBRID' | 'NONE'

export interface CareLevelAssessment {
  id: string
  encounterId: string
  careLevelId: string
  careLevelName: string
  stage: CareStage
  basis: string
  /** 生效日期，yyyy-MM-dd。 */
  effectiveDate: string
  assessorId: string
  assessorName: string
  assessedAt: string
  /** 生效日期在未来、尚未生效（待生效）；旧接口缺失时前端按 effectiveDate 兜底判断。 */
  pendingEffective?: boolean
}

export interface CareLevelAssessmentOverview {
  /** 当前已生效评估（不含待生效）；无已生效评估时为 null。 */
  current: CareLevelAssessment | null
  /** 下一条待生效评估；无未来评估或旧接口缺失时为 null/undefined。 */
  pending?: CareLevelAssessment | null
  /** 系统建议分期（按住院天数/病情推导），无建议时为 null。 */
  suggestedStage: CareStage | null
  /** 系统建议护理级别，字典 careLevelId；无建议时为 null。 */
  suggestedCareLevelId: string | null
  /** 评估历史，最新在前由后端保证；前端展示前再按评估时间兜底排序。 */
  history: CareLevelAssessment[]
}

export interface CreateCareLevelAssessmentBody {
  careLevelId: string
  stage: CareStage
  basis: string
  /** 生效日期，yyyy-MM-dd。 */
  effectiveDate: string
}

export interface ServiceCandidate {
  serviceCode: string
  serviceName: string
  category: ServiceCategory
  /** 单价（元）。 */
  unitPrice: number
  /** 计价单位，如 次 / 天 / 小时。 */
  unit: string
  /** 推荐分，越高越靠前。 */
  score: number
  reasons: string[]
  /** 建议频次，如 每日2次；护士确认时可改。 */
  suggestedFrequency: string
}

export interface ServiceRecommendation {
  recommendationId: string
  engine: RecommendationEngine
  generatedAt: string
  expiresAt: string
  candidates: ServiceCandidate[]
}

export interface ConfirmServiceItem {
  serviceCode: string
  frequency: string
}

export interface ConfirmServiceRecommendationBody {
  recommendationId: string
  items: ConfirmServiceItem[]
}

export interface ConfirmServiceRecommendationResult {
  createdTaskIds: string[]
  createdCount: number
}

export function fetchCareLevelAssessments(encounterId: string): Promise<CareLevelAssessmentOverview> {
  return apiGet<CareLevelAssessmentOverview>(`/encounters/${encounterId}/care-level-assessments`)
}

export function createCareLevelAssessment(
  encounterId: string,
  body: CreateCareLevelAssessmentBody,
  idempotencyKey: string,
): Promise<CareLevelAssessment> {
  return apiPost<CareLevelAssessment>(`/encounters/${encounterId}/care-level-assessments`, body, idempotencyKey)
}

export function generateServiceRecommendations(
  encounterId: string,
  idempotencyKey: string,
): Promise<ServiceRecommendation> {
  return apiPost<ServiceRecommendation>(`/encounters/${encounterId}/service-recommendations`, {}, idempotencyKey)
}

export function confirmServiceRecommendations(
  encounterId: string,
  body: ConfirmServiceRecommendationBody,
  idempotencyKey: string,
): Promise<ConfirmServiceRecommendationResult> {
  return apiPost<ConfirmServiceRecommendationResult>(
    `/encounters/${encounterId}/service-recommendations/confirm`,
    body,
    idempotencyKey,
  )
}
