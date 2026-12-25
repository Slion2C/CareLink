import type { IntentAction } from '@/api/ai'
import { FREQUENCY_LABELS, frequencyLabel } from '@/utils/labels'
import { completeOrderItem } from './orderItemCatalog'

/**
 * 一段话批量开医嘱草稿卡片的可编辑字段（Phase 5）。
 * 解析结果 parameters 优先；后端未回填频次/疗程时，从原文片段兜底解析，
 * 使「输液 Q8H 5天」类草稿展示与提交一致。确认时经 overrides 带回后端。
 */
export interface BatchDraftEdit {
  frequencyCode: string
  durationDays: number
  /** 单价（元）：目录回填或手动填写；0 且未匹配时草稿卡提示未匹配价格。 */
  unitPrice: number
  unit: string
  priceMatched: boolean
}

export const BATCH_DRAFT_MIN_DAYS = 1
export const BATCH_DRAFT_MAX_DAYS = 30

const KNOWN_FREQUENCIES = new Set(Object.keys(FREQUENCY_LABELS))

export function isOrderDraftAction(action: IntentAction): boolean {
  return action.type === 'CREATE_ORDER_DRAFT'
}

function clampDays(value: number): number {
  if (!Number.isFinite(value)) return BATCH_DRAFT_MIN_DAYS
  return Math.min(BATCH_DRAFT_MAX_DAYS, Math.max(BATCH_DRAFT_MIN_DAYS, Math.round(value)))
}

/** 从原文片段识别频次码（与后端频次码一致）；识别不到返回空串。 */
export function frequencyCodeFromText(text: string): string {
  const upper = text.toUpperCase()
  // 长码优先，避免 Q12H 被更短模式误命中
  for (const code of ['Q12H', 'Q8H', 'Q6H', 'Q4H', 'QOD', 'BID', 'TID', 'QN', 'QD']) {
    if (upper.includes(code)) return code
  }
  if (/每\s*12\s*小时/.test(text)) return 'Q12H'
  if (/每\s*8\s*小时/.test(text)) return 'Q8H'
  if (/每\s*6\s*小时/.test(text)) return 'Q6H'
  if (/每\s*4\s*小时/.test(text)) return 'Q4H'
  if (text.includes('每晚') || text.includes('睡前')) return 'QN'
  if (text.includes('隔日')) return 'QOD'
  if (text.includes('每日三次') || text.includes('一天三次')) return 'TID'
  if (text.includes('每日两次') || text.includes('一天两次')) return 'BID'
  if (text.includes('每日一次') || text.includes('一天一次')) return 'QD'
  return ''
}

/** 从原文片段识别疗程天数（如「5天」「疗程7天」）；识别不到返回 null。 */
export function durationDaysFromText(text: string): number | null {
  const match = text.match(/(\d{1,2})\s*天/)
  if (!match) return null
  const days = Number(match[1])
  return days >= BATCH_DRAFT_MIN_DAYS ? clampDays(days) : null
}

function actionText(action: IntentAction): string {
  const segment = action.parameters?.segment
  return [typeof segment === 'string' ? segment : '', ...(action.evidence ?? [])].join(' ')
}

/** 单条草稿的初始可编辑值：parameters 优先，原文兜底，疗程默认 1 天。 */
export function initialBatchDraftEdit(action: IntentAction): BatchDraftEdit {
  const rawFrequency = action.parameters?.frequencyCode
  const parameterFrequency = typeof rawFrequency === 'string' ? rawFrequency.trim().toUpperCase() : ''
  const frequencyCode = KNOWN_FREQUENCIES.has(parameterFrequency)
    ? parameterFrequency
    : frequencyCodeFromText(actionText(action))

  const rawDays = action.parameters?.durationDays
  const parameterDays = typeof rawDays === 'number' ? rawDays
    : typeof rawDays === 'string' && rawDays.trim() ? Number(rawDays)
      : NaN
  const durationDays = Number.isFinite(parameterDays) && parameterDays >= BATCH_DRAFT_MIN_DAYS
    ? clampDays(parameterDays)
    : durationDaysFromText(actionText(action)) ?? BATCH_DRAFT_MIN_DAYS

  // 单价：后端 parameters 回填优先，缺失时前端目录按名称兜底匹配。
  const rawPrice = action.parameters?.unitPrice
  const parameterPrice = typeof rawPrice === 'number' ? rawPrice
    : typeof rawPrice === 'string' && rawPrice.trim() ? Number(rawPrice)
      : NaN
  const itemName = typeof action.parameters?.itemName === 'string' ? action.parameters.itemName : ''
  const catalog = Number.isFinite(parameterPrice) && parameterPrice > 0
    ? null
    : completeOrderItem(itemName)
  const catalogMatched = catalog?.source === 'catalog' && catalog.unitPrice > 0
  const unitPrice = Number.isFinite(parameterPrice) && parameterPrice > 0
    ? parameterPrice
    : catalogMatched ? catalog.unitPrice : 0
  const rawUnit = action.parameters?.unit
  const unit = typeof rawUnit === 'string' && rawUnit.trim()
    ? rawUnit.trim()
    : catalogMatched ? catalog.unit : ''
  const priceMatched = action.parameters?.priceMatched === true || unitPrice > 0

  return { frequencyCode, durationDays, unitPrice, unit, priceMatched }
}

/** 为全部医嘱草稿动作建立编辑态（非医嘱动作不建）。 */
export function initialBatchDraftEdits(
  actions: readonly IntentAction[],
): Record<string, BatchDraftEdit> {
  const edits: Record<string, BatchDraftEdit> = {}
  for (const action of actions) {
    if (isOrderDraftAction(action)) {
      edits[action.actionId] = initialBatchDraftEdit(action)
    }
  }
  return edits
}

/**
 * 组装 confirm overrides：仅已勾选的医嘱草稿，带频次与疗程天数。
 * 频次未指定时不带 frequencyCode（保留后端解析值），疗程始终带上。
 */
export function buildBatchConfirmOverrides(
  actions: readonly IntentAction[],
  selectedActionIds: readonly string[],
  edits: Record<string, BatchDraftEdit>,
): Record<string, { frequencyCode?: string; durationDays: number; unitPrice: number; unit: string }> {
  const selected = new Set(selectedActionIds)
  const overrides: Record<string, { frequencyCode?: string; durationDays: number; unitPrice: number; unit: string }> = {}
  for (const action of actions) {
    if (!selected.has(action.actionId) || !isOrderDraftAction(action)) continue
    const edit = edits[action.actionId] ?? initialBatchDraftEdit(action)
    const frequencyCode = (edit.frequencyCode ?? '').trim().toUpperCase()
    overrides[action.actionId] = {
      ...(KNOWN_FREQUENCIES.has(frequencyCode) ? { frequencyCode } : {}),
      durationDays: clampDays(edit.durationDays),
      unitPrice: Number.isFinite(edit.unitPrice) && edit.unitPrice > 0 ? edit.unitPrice : 0,
      unit: (edit.unit ?? '').trim(),
    }
  }
  return overrides
}

/** 草稿卡片摘要文案，如「每8小时一次（Q8H） · 疗程 5 天」。 */
export function batchDraftSummary(edit: BatchDraftEdit): string {
  const frequency = edit.frequencyCode ? frequencyLabel(edit.frequencyCode) : '未指定频次'
  const price = edit.unitPrice > 0
    ? `单价 ¥${edit.unitPrice.toFixed(2)}${edit.unit ? `/${edit.unit}` : ''}`
    : '未匹配价格'
  return `${frequency} · 疗程 ${clampDays(edit.durationDays)} 天 · ${price}`
}
