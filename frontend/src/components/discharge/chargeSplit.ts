import type {
  AccountChargeCategory,
  AccountDailyCharge,
  AccountSummary,
  ChargeItem,
} from '@/api/discharge'
import { chargeCategoryLabel, insuranceTypeLabel } from '@/utils/labels'

/**
 * issue #22 费用/医保拆分展示归一化。
 *
 * 后端新字段只增不删，但演示数据/旧接口可能缺字段：缺失一律按「待确认」处理，
 * 自付/报销金额为 null 时显示「待确认」，绝不显示 0 冒充已拆分。
 * 账户汇总（categories/daily/自付/报销/待确认总额）以服务端为准；
 * 服务端未给时才按当前费用行推导（作废行不计入），保证旧数据也能看分类/日构成。
 * 作废（VOID）行拆分清零标注：单行文案显示「已作废」与 ¥0.00，
 * 即使存量数据残留作废前拆分金额也不展示、不计入推导汇总。
 */

export interface ChargeCategoryRow {
  key: string
  categoryLabel: string
  amount: number
  selfPayAmount: number | null
  reimbursableAmount: number | null
  count: number
  /** 该分类仍有费用未完成拆分（自付+报销小于分类金额，或拆分金额缺失）。 */
  hasPending: boolean
}

export interface ChargeDailyRow {
  chargeDate: string
  amount: number
  selfPayAmount: number | null
  reimbursableAmount: number | null
  hasPending: boolean
}

export interface ChargeSplitSummary {
  insuranceType: string | null
  insuranceLabel: string
  /** 已拆分自付合计；无任何已拆分数据时为 null（待确认）。 */
  selfPayAmount: number | null
  /** 已拆分医保报销合计；无任何已拆分数据时为 null（待确认）。 */
  reimbursableAmount: number | null
  /** 待确认拆分总额；完全无账户/费用数据时为 null。 */
  pendingSplitAmount: number | null
  pendingCount: number
  categories: ChargeCategoryRow[]
  daily: ChargeDailyRow[]
}

const EPSILON = 0.005

function finiteNumber(value: number | null | undefined): number | null {
  return typeof value === 'number' && Number.isFinite(value) ? value : null
}

function roundMoney(value: number): number {
  return Math.round(value * 100) / 100
}

type ChargeSplitFields = Pick<ChargeItem, 'splitStatus' | 'selfPayAmount' | 'reimbursableAmount'>
  & { status?: string | null }

/** 作废行：费用状态 VOID 或拆分状态 VOID，拆分金额一律清零、不计入汇总。 */
export function isChargeVoid(item: Pick<ChargeSplitFields, 'splitStatus' | 'status'>): boolean {
  return item.status === 'VOID' || item.splitStatus === 'VOID'
}

/** 单行费用拆分是否待确认：显式 PENDING_INSURANCE，或自付/报销任一缺失；作废行不算待确认。 */
export function isChargeSplitPending(item: ChargeSplitFields): boolean {
  if (isChargeVoid(item)) return false
  if (item.splitStatus === 'PENDING_INSURANCE') return true
  return finiteNumber(item.selfPayAmount) == null || finiteNumber(item.reimbursableAmount) == null
}

export function chargeSplitStatusLabel(item: ChargeSplitFields): string {
  if (isChargeVoid(item)) return '已作废'
  return isChargeSplitPending(item) ? '待确认' : '已拆分'
}

/** 拆分金额文案：待确认/缺失显示「待确认」，不显示 ¥0.00。 */
export function splitMoneyText(value: number | null | undefined): string {
  const amount = finiteNumber(value)
  return amount == null ? '待确认' : `¥${amount.toFixed(2)}`
}

/**
 * 费用行自付/报销文案。显式待确认时即使带了暂定数值也不展示；
 * 未标状态时按字段逐个判断，已给出的金额照常显示、缺失的显示「待确认」。
 */
export function chargeSplitMoneyText(
  item: ChargeSplitFields,
  field: 'selfPayAmount' | 'reimbursableAmount',
): string {
  // 作废行拆分清零：存量残留金额不展示。
  if (isChargeVoid(item)) return '¥0.00'
  if (item.splitStatus === 'PENDING_INSURANCE') return '待确认'
  return splitMoneyText(item[field])
}

export function chargeRowCategoryLabel(item: Pick<ChargeItem, 'category' | 'categoryLabel' | 'sourceType'>): string {
  return chargeCategoryLabel(item.category, item.categoryLabel, item.sourceType)
}

function rowHasPending(amount: number, selfPay: number | null, reimbursable: number | null): boolean {
  if (amount <= EPSILON) return false
  if (selfPay == null || reimbursable == null) return true
  return selfPay + reimbursable < amount - EPSILON
}

function normalizeCategories(categories: readonly AccountChargeCategory[]): ChargeCategoryRow[] {
  return categories.map((row, index) => {
    const amount = finiteNumber(row.amount) ?? 0
    const selfPayAmount = finiteNumber(row.selfPayAmount)
    const reimbursableAmount = finiteNumber(row.reimbursableAmount)
    return {
      key: `${row.category || 'category'}-${index}`,
      categoryLabel: chargeCategoryLabel(row.category, row.categoryLabel),
      amount,
      selfPayAmount,
      reimbursableAmount,
      count: typeof row.count === 'number' && Number.isFinite(row.count) ? row.count : 0,
      hasPending: rowHasPending(amount, selfPayAmount, reimbursableAmount),
    }
  })
}

function normalizeDaily(daily: readonly AccountDailyCharge[]): ChargeDailyRow[] {
  return daily
    .map((row) => {
      const amount = finiteNumber(row.amount) ?? 0
      const selfPayAmount = finiteNumber(row.selfPayAmount)
      const reimbursableAmount = finiteNumber(row.reimbursableAmount)
      return {
        chargeDate: row.chargeDate || '—',
        amount,
        selfPayAmount,
        reimbursableAmount,
        hasPending: rowHasPending(amount, selfPayAmount, reimbursableAmount),
      }
    })
    .sort((left, right) => left.chargeDate.localeCompare(right.chargeDate))
}

interface DerivedBucket {
  amount: number
  selfPayAmount: number | null
  reimbursableAmount: number | null
  count: number
  hasPending: boolean
}

function accumulate(bucket: DerivedBucket, item: ChargeItem): void {
  bucket.amount = roundMoney(bucket.amount + (finiteNumber(item.amount) ?? 0))
  bucket.count += 1
  if (isChargeSplitPending(item)) bucket.hasPending = true
  if (item.splitStatus !== 'PENDING_INSURANCE') {
    const selfPay = finiteNumber(item.selfPayAmount)
    if (selfPay != null) bucket.selfPayAmount = roundMoney((bucket.selfPayAmount ?? 0) + selfPay)
    const reimbursable = finiteNumber(item.reimbursableAmount)
    if (reimbursable != null) {
      bucket.reimbursableAmount = roundMoney((bucket.reimbursableAmount ?? 0) + reimbursable)
    }
  }
}

function emptyBucket(): DerivedBucket {
  return { amount: 0, selfPayAmount: null, reimbursableAmount: null, count: 0, hasPending: false }
}

/** 旧接口未给分类/日汇总时，按费用行（不含已作废）推导。 */
function deriveCategories(charges: readonly ChargeItem[]): ChargeCategoryRow[] {
  const buckets = new Map<string, { label: string; bucket: DerivedBucket }>()
  for (const item of charges) {
    if (isChargeVoid(item)) continue
    const label = chargeRowCategoryLabel(item)
    const entry = buckets.get(label) ?? { label, bucket: emptyBucket() }
    accumulate(entry.bucket, item)
    buckets.set(label, entry)
  }
  return Array.from(buckets.values())
    .map(({ label, bucket }) => ({
      key: label,
      categoryLabel: label,
      amount: bucket.amount,
      selfPayAmount: bucket.selfPayAmount,
      reimbursableAmount: bucket.reimbursableAmount,
      count: bucket.count,
      hasPending: bucket.hasPending,
    }))
    .sort((left, right) => right.amount - left.amount)
}

function deriveDaily(charges: readonly ChargeItem[]): ChargeDailyRow[] {
  const buckets = new Map<string, DerivedBucket>()
  for (const item of charges) {
    if (isChargeVoid(item)) continue
    const date = item.chargeDate || '—'
    const bucket = buckets.get(date) ?? emptyBucket()
    accumulate(bucket, item)
    buckets.set(date, bucket)
  }
  return Array.from(buckets.entries())
    .map(([chargeDate, bucket]) => ({
      chargeDate,
      amount: bucket.amount,
      selfPayAmount: bucket.selfPayAmount,
      reimbursableAmount: bucket.reimbursableAmount,
      hasPending: bucket.hasPending,
    }))
    .sort((left, right) => left.chargeDate.localeCompare(right.chargeDate))
}

export function buildChargeSplitSummary(
  account: AccountSummary | null | undefined,
  charges: readonly ChargeItem[] = [],
): ChargeSplitSummary {
  const activeCharges = charges.filter((item) => !isChargeVoid(item))
  const pendingCharges = activeCharges.filter(isChargeSplitPending)

  const insuranceType = account?.insuranceType
    ?? activeCharges.find((item) => item.insuranceType)?.insuranceType
    ?? null

  const derivedSelfPay = activeCharges.reduce<number | null>((sum, item) => {
    if (item.splitStatus === 'PENDING_INSURANCE') return sum
    const value = finiteNumber(item.selfPayAmount)
    return value == null ? sum : roundMoney((sum ?? 0) + value)
  }, null)
  const derivedReimbursable = activeCharges.reduce<number | null>((sum, item) => {
    if (item.splitStatus === 'PENDING_INSURANCE') return sum
    const value = finiteNumber(item.reimbursableAmount)
    return value == null ? sum : roundMoney((sum ?? 0) + value)
  }, null)

  const pendingSplitAmount = finiteNumber(account?.pendingSplitAmount)
    ?? (account == null && activeCharges.length === 0
      ? null
      : roundMoney(pendingCharges.reduce((sum, item) => sum + (finiteNumber(item.amount) ?? 0), 0)))

  return {
    insuranceType,
    insuranceLabel: insuranceTypeLabel(insuranceType),
    selfPayAmount: finiteNumber(account?.selfPayAmount) ?? derivedSelfPay,
    reimbursableAmount: finiteNumber(account?.reimbursableAmount) ?? derivedReimbursable,
    pendingSplitAmount,
    pendingCount: pendingCharges.length,
    categories: account?.categories?.length ? normalizeCategories(account.categories) : deriveCategories(charges),
    daily: account?.daily?.length ? normalizeDaily(account.daily) : deriveDaily(charges),
  }
}
