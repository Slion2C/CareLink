import type {
  CareLevelAssessment,
  CareLevelAssessmentOverview,
  CareStage,
  ConfirmServiceRecommendationBody,
  CreateCareLevelAssessmentBody,
  ServiceCandidate,
} from '@/api/careAssessment'
import type { CareLevel } from '@/api/config'
import { careStageLabel } from '@/utils/labels'

/**
 * issue #23 护理评估 / 服务推荐的纯逻辑（表单默认值、校验、确认 payload 组装），
 * 与面板组件解耦以便单测；不发请求、不碰 DOM。
 */

export const CARE_STAGE_OPTIONS: Array<{ value: CareStage; label: string }> = [
  { value: 'EARLY', label: careStageLabel('EARLY') },
  { value: 'PROGRESSIVE', label: careStageLabel('PROGRESSIVE') },
  { value: 'LATE', label: careStageLabel('LATE') },
]

/** 字典中可用于评估的护理级别：仅启用项，按级别序/排序号升序。 */
export function activeCareLevels(levels: readonly CareLevel[]): CareLevel[] {
  return levels
    .filter((level) => level.status === 'ACTIVE')
    .slice()
    .sort((a, b) => (a.levelOrder - b.levelOrder) || ((a.sortNo ?? 0) - (b.sortNo ?? 0)))
}

export interface AssessmentForm {
  careLevelId: string
  stage: CareStage
  basis: string
  effectiveDate: string
}

/**
 * 评估表单默认值：已有当前评估时预填当前级别/分期，系统建议仅作提示文案，
 * 避免护士盲目保存把级别/分期降到建议值；无当前评估时才预填系统建议
 * （级别须在启用字典内），再无建议则字典首项/初期。当前级别已停用不在
 * 启用字典内时无法选中，级别回退系统建议/字典首项，分期仍沿用当前评估。
 */
export function defaultAssessmentForm(
  overview: CareLevelAssessmentOverview | null,
  levels: readonly CareLevel[],
  today: string,
): AssessmentForm {
  const active = activeCareLevels(levels)
  const suggestedLevelId = overview?.suggestedCareLevelId ?? ''
  const currentLevelId = overview?.current?.careLevelId ?? ''
  const inActive = (levelId: string) =>
    active.some((level) => level.careLevelId === levelId)
  const careLevelId = overview?.current
    ? inActive(currentLevelId)
      ? currentLevelId
      : inActive(suggestedLevelId)
        ? suggestedLevelId
        : active[0]?.careLevelId ?? ''
    : inActive(suggestedLevelId)
      ? suggestedLevelId
      : active[0]?.careLevelId ?? ''
  return {
    careLevelId,
    stage: overview?.current?.stage ?? overview?.suggestedStage ?? 'EARLY',
    basis: '',
    effectiveDate: today,
  }
}

/** 返回首个校验错误文案；通过返回空串。 */
export function validateAssessmentForm(form: AssessmentForm): string {
  if (!form.careLevelId.trim()) return '请选择护理级别'
  if (!CARE_STAGE_OPTIONS.some((option) => option.value === form.stage)) return '请选择病情分期'
  if (!form.basis.trim()) return '请填写评估依据'
  if (!/^\d{4}-\d{2}-\d{2}$/.test(form.effectiveDate.trim())) return '请选择生效日期'
  return ''
}

export function buildAssessmentBody(form: AssessmentForm): CreateCareLevelAssessmentBody {
  return {
    careLevelId: form.careLevelId.trim(),
    stage: form.stage,
    basis: form.basis.trim(),
    effectiveDate: form.effectiveDate.trim(),
  }
}

/** 历史时间线排序：评估时间倒序（后端已保证时为无副作用兜底）。 */
export function sortAssessmentHistory(
  history: readonly CareLevelAssessment[],
): CareLevelAssessment[] {
  return history.slice().sort((a, b) => b.assessedAt.localeCompare(a.assessedAt))
}

/** 当前评估一句话摘要，如「一级护理 · 进展期」；未评估返回提示文案。待生效评估不算当前。 */
export function currentAssessmentSummary(overview: CareLevelAssessmentOverview | null): string {
  const current = overview?.current
  if (!current) return '尚未评估护理级别'
  return `${current.careLevelName} · ${careStageLabel(current.stage)}`
}

function localToday(): string {
  const now = new Date()
  const month = String(now.getMonth() + 1).padStart(2, '0')
  const day = String(now.getDate()).padStart(2, '0')
  return `${now.getFullYear()}-${month}-${day}`
}

/**
 * 是否待生效：优先后端 pendingEffective 标记；旧接口缺失时按生效日期晚于
 * 业务日期（today，yyyy-MM-dd）兜底判断，未来评估不得当作当前级别展示。
 */
export function isPendingAssessment(
  item: Pick<CareLevelAssessment, 'effectiveDate' | 'pendingEffective'>,
  today: string = localToday(),
): boolean {
  if (typeof item.pendingEffective === 'boolean') return item.pendingEffective
  return Boolean(item.effectiveDate) && item.effectiveDate > today
}

/** 历史行生效状态文案：待生效 / 已生效。 */
export function assessmentEffectiveLabel(
  item: Pick<CareLevelAssessment, 'effectiveDate' | 'pendingEffective'>,
  today: string = localToday(),
): string {
  return isPendingAssessment(item, today) ? '待生效' : '已生效'
}

/** 下一条待生效评估：优先后端 pending，缺失时从历史中取生效日期最近的未来评估。 */
export function pendingAssessment(
  overview: CareLevelAssessmentOverview | null,
  today: string = localToday(),
): CareLevelAssessment | null {
  if (!overview) return null
  if (overview.pending) return overview.pending
  const future = (overview.history ?? [])
    .filter((item) => isPendingAssessment(item, today))
    .slice()
    .sort((a, b) => a.effectiveDate.localeCompare(b.effectiveDate)
      || b.assessedAt.localeCompare(a.assessedAt))
  return future[0] ?? null
}

/** 待生效一句话摘要，如「待生效：二级护理 · 晚期（2026-12-28 生效）」；无待生效返回空串。 */
export function pendingAssessmentSummary(
  overview: CareLevelAssessmentOverview | null,
  today: string = localToday(),
): string {
  const pending = pendingAssessment(overview, today)
  if (!pending) return ''
  return `待生效：${pending.careLevelName} · ${careStageLabel(pending.stage)}（${pending.effectiveDate} 生效）`
}

export interface CandidateSelection {
  candidate: ServiceCandidate
  selected: boolean
  ignored: boolean
  frequency: string
}

/** 候选按推荐分倒序初始化为全选，频次预填建议频次，护士可取消/忽略/改频次。 */
export function initCandidateSelections(
  candidates: readonly ServiceCandidate[],
): CandidateSelection[] {
  return candidates
    .slice()
    .sort((a, b) => b.score - a.score)
    .map((candidate) => ({
      candidate,
      selected: true,
      ignored: false,
      frequency: candidate.suggestedFrequency ?? '',
    }))
}

export function selectedCandidateCount(selections: readonly CandidateSelection[]): number {
  return selections.filter((item) => item.selected && !item.ignored).length
}

/** 返回首个校验错误文案；通过返回空串。 */
export function validateCandidateSelections(selections: readonly CandidateSelection[]): string {
  const chosen = selections.filter((item) => item.selected && !item.ignored)
  if (chosen.length === 0) return '请至少勾选一项服务'
  const missing = chosen.find((item) => !item.frequency.trim())
  if (missing) return `请填写「${missing.candidate.serviceName}」的执行频次`
  return ''
}

/** 组装 confirm payload：仅勾选且未忽略项，频次去空白；不带价格/理由等展示字段。 */
export function buildConfirmPayload(
  recommendationId: string,
  selections: readonly CandidateSelection[],
): ConfirmServiceRecommendationBody {
  return {
    recommendationId,
    items: selections
      .filter((item) => item.selected && !item.ignored)
      .map((item) => ({
        serviceCode: item.candidate.serviceCode,
        frequency: item.frequency.trim(),
      })),
  }
}

/** 单价展示，如「¥25.00/次」；价格缺失兜底「—」。 */
export function formatUnitPrice(unitPrice?: number | null, unit?: string | null): string {
  if (unitPrice == null || Number.isNaN(Number(unitPrice))) return '—'
  const price = `¥${Number(unitPrice).toFixed(2)}`
  const suffix = unit?.trim()
  return suffix ? `${price}/${suffix}` : price
}

/** 推荐是否已过期（expiresAt 缺失/不可解析时不误判为过期）。 */
export function isRecommendationExpired(expiresAt?: string | null, now: Date = new Date()): boolean {
  if (!expiresAt) return false
  const expiry = new Date(expiresAt).getTime()
  if (Number.isNaN(expiry)) return false
  return expiry <= now.getTime()
}
