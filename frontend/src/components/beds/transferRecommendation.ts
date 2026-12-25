import type { TransferAddBedOption, TransferCandidate } from '@/api/beds'
import { labelOf } from '@/utils/labels'

/**
 * 排序来源中文表述：智能排序（AI 顺序与规则不同）/ 规则排序（含 AI 同序）/ 无候选，
 * 不向界面暴露英文枚举。无候选时标「无候选」，不冒充规则排序。
 */
export function transferEngineLabel(engine?: string | null): string {
  if (engine === 'HYBRID') return '智能排序'
  if (engine === 'NONE') return '无候选'
  return '规则排序'
}

/** 医生职称中文：复用 labels 映射（主任医师/主治医师/住院医师），未知时兜底「医生」。 */
export function doctorTitleLabel(title?: string | null): string {
  if (!title) return '医生'
  const label = labelOf(title)
  return label === '未知状态' || label === '—' ? '医生' : label
}

/** 候选床位与当前患者所在位置的关系标签。 */
export function transferScopeLabel(
  candidate: Pick<TransferCandidate, 'sameDepartment' | 'sameWard'>,
): string {
  if (candidate.sameWard) return '同病区'
  if (candidate.sameDepartment) return '同科室 · 跨病区'
  return '跨科室调配'
}

export function formatDailyFee(fee?: number | null): string {
  if (fee == null || Number.isNaN(Number(fee))) return '—'
  return `¥${Number(fee).toFixed(2)}`
}

export interface FeeDeltaView {
  text: string
  /** up=涨价（红） down=降价（绿） flat=持平 unknown=无数据 */
  tone: 'up' | 'down' | 'flat' | 'unknown'
}

/**
 * 候选日费与当前日费的价差展示。
 * 优先使用后端 dailyFeeDelta；缺失时用 estimatedDailyFee - currentDailyFee 推算。
 */
export function formatFeeDelta(
  candidate: Pick<TransferCandidate, 'dailyFeeDelta' | 'estimatedDailyFee'>,
  currentDailyFee?: number | null,
): FeeDeltaView {
  let delta = candidate.dailyFeeDelta
  if (delta == null && candidate.estimatedDailyFee != null && currentDailyFee != null) {
    delta = Number(candidate.estimatedDailyFee) - Number(currentDailyFee)
  }
  if (delta == null || Number.isNaN(Number(delta))) {
    return { text: '价差未知', tone: 'unknown' }
  }
  const value = Math.round(Number(delta) * 100) / 100
  if (value > 0) return { text: `较当前 +¥${value.toFixed(2)}/天`, tone: 'up' }
  if (value < 0) return { text: `较当前 -¥${Math.abs(value).toFixed(2)}/天`, tone: 'down' }
  return { text: '与当前日费持平', tone: 'flat' }
}

/** 加床选项是否禁用：不可加床，或超限需主任审批但当前角色不能审批。 */
export function isAddBedOptionDisabled(
  option: Pick<TransferAddBedOption, 'canAdd' | 'requiresChiefApproval'>,
  canApproveOverflowBed: boolean,
): boolean {
  if (!option.canAdd) return true
  return option.requiresChiefApproval && !canApproveOverflowBed
}

/** 加床选项禁用原因（中文）；可执行时返回空串。 */
export function addBedOptionDisabledHint(
  option: Pick<TransferAddBedOption, 'canAdd' | 'requiresChiefApproval'>,
  canApproveOverflowBed: boolean,
): string {
  if (!option.canAdd) return '该病房暂不可加床'
  if (option.requiresChiefApproval && !canApproveOverflowBed) {
    return '超上限加床只有主任医师可批，当前角色不可执行'
  }
  return ''
}
