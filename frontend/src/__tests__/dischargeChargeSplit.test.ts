import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import type { AccountSummary, ChargeItem } from '../api/discharge'
import {
  buildChargeSplitSummary,
  chargeRowCategoryLabel,
  chargeSplitMoneyText,
  chargeSplitStatusLabel,
  isChargeSplitPending,
  isChargeVoid,
  splitMoneyText,
} from '../components/discharge/chargeSplit'
import { chargeCategoryLabel, insuranceTypeLabel } from '../utils/labels'

/**
 * issue #22 Phase 3 费用/医保结算页：拆分展示、待确认状态、分类/日汇总，
 * 以及旧接口缺新字段时的防御性渲染（缺失按待确认，绝不显示 0）。
 */

function charge(overrides: Partial<ChargeItem> = {}): ChargeItem {
  return {
    chargeId: '6001',
    encounterId: '5001',
    chargeKey: 'BED:5001:2026-12-21',
    sourceType: 'BED_DAILY',
    sourceId: 'B101',
    itemCode: 'BED-STD',
    itemName: '双人间床位费',
    quantity: 1,
    unit: '日',
    unitPrice: 120,
    amount: 120,
    chargeDate: '2026-12-21',
    status: 'UNBILLED',
    settlementNo: null,
    payOrderNo: null,
    voidReason: null,
    selfPayFlag: false,
    reimbursableFlag: true,
    version: 0,
    category: 'BED',
    categoryLabel: '床位费',
    selfPayAmount: 36,
    reimbursableAmount: 84,
    insuranceType: 'EMPLOYEE_MI',
    splitStatus: 'CONFIRMED',
    splitRuleSource: 'LOCAL_RULE',
    ...overrides,
  }
}

function account(overrides: Partial<AccountSummary> = {}): AccountSummary {
  return {
    encounterId: '5001',
    inpatientNo: 'IP202612210001',
    occurredAmount: 320,
    settledAmount: 0,
    outstandingAmount: 320,
    settlementStatus: 'UNSETTLED',
    payOrderNo: null,
    payStatus: null,
    source: 'LOCAL',
    lastSyncedAt: '2026-12-21T01:00:00Z',
    insuranceType: 'EMPLOYEE_MI',
    selfPayAmount: 60,
    reimbursableAmount: 140,
    pendingSplitAmount: 120,
    categories: [
      { category: 'BED', categoryLabel: '床位费', amount: 120, selfPayAmount: 36, reimbursableAmount: 84, count: 1 },
      { category: 'DRUG', categoryLabel: '药品费', amount: 200, selfPayAmount: 24, reimbursableAmount: 56, count: 2 },
    ],
    daily: [
      { chargeDate: '2026-12-22', amount: 200, selfPayAmount: null, reimbursableAmount: null },
      { chargeDate: '2026-12-21', amount: 120, selfPayAmount: 36, reimbursableAmount: 84 },
    ],
    ...overrides,
  }
}

describe('医保类型与费用分类中文映射', () => {
  it('maps all insurance types and treats unknown as 未知 (never defaults to 自费)', () => {
    expect(insuranceTypeLabel('EMPLOYEE_MI')).toBe('职工医保')
    expect(insuranceTypeLabel('RESIDENT_MI')).toBe('居民医保')
    expect(insuranceTypeLabel('SELF_PAY')).toBe('自费')
    expect(insuranceTypeLabel('COMMERCIAL')).toBe('商业保险')
    expect(insuranceTypeLabel('CROSS_PROVINCE')).toBe('异地医保')
    expect(insuranceTypeLabel(null)).toBe('未知')
    expect(insuranceTypeLabel(undefined)).toBe('未知')
    expect(insuranceTypeLabel('SOMETHING_ELSE')).toBe('未知')
  })

  it('prefers backend categoryLabel and never leaks English codes', () => {
    expect(chargeCategoryLabel('BED', '床位费（双人间）')).toBe('床位费（双人间）')
    expect(chargeCategoryLabel('DRUG', null)).toBe('药品费')
    expect(chargeCategoryLabel('OTHER', null)).toBe('其他费用')
    expect(chargeCategoryLabel(null, null, 'BED_DAILY')).toBe('床位费')
    expect(chargeCategoryLabel('UNKNOWN_CODE', 'UNKNOWN_CODE')).toBe('其他费用')
    expect(chargeCategoryLabel(null, null)).toBe('其他费用')
    expect(chargeRowCategoryLabel(charge({ category: undefined, categoryLabel: undefined }))).toBe('床位费')
  })
})

describe('费用行拆分展示与待确认状态', () => {
  it('shows ¥ amounts with two decimals for split charges', () => {
    const item = charge()
    expect(isChargeSplitPending(item)).toBe(false)
    expect(chargeSplitStatusLabel(item)).toBe('已拆分')
    expect(chargeSplitMoneyText(item, 'selfPayAmount')).toBe('¥36.00')
    expect(chargeSplitMoneyText(item, 'reimbursableAmount')).toBe('¥84.00')
    expect(splitMoneyText(0)).toBe('¥0.00')
  })

  it('shows 待确认 instead of 0 for pending or missing split amounts', () => {
    const pending = charge({ splitStatus: 'PENDING_INSURANCE', selfPayAmount: null, reimbursableAmount: null })
    expect(isChargeSplitPending(pending)).toBe(true)
    expect(chargeSplitStatusLabel(pending)).toBe('待确认')
    expect(chargeSplitMoneyText(pending, 'selfPayAmount')).toBe('待确认')
    expect(chargeSplitMoneyText(pending, 'reimbursableAmount')).toBe('待确认')

    // 显式待确认时暂定数值也不展示
    const provisional = charge({ splitStatus: 'PENDING_INSURANCE', selfPayAmount: 10, reimbursableAmount: 110 })
    expect(chargeSplitMoneyText(provisional, 'selfPayAmount')).toBe('待确认')

    // 旧接口完全缺新字段：按待确认处理，不崩、不显示 0
    const legacy = charge({
      category: undefined, categoryLabel: undefined, selfPayAmount: undefined,
      reimbursableAmount: undefined, insuranceType: undefined, splitStatus: undefined,
    })
    expect(isChargeSplitPending(legacy)).toBe(true)
    expect(chargeSplitMoneyText(legacy, 'selfPayAmount')).toBe('待确认')
    expect(splitMoneyText(null)).toBe('待确认')
    expect(splitMoneyText(undefined)).toBe('待确认')
  })
})

describe('作废费用行拆分清零展示', () => {
  it('shows 已作废 and ¥0.00 for void rows even with stale split amounts', () => {
    // 存量 VOID 行残留作废前拆分（36/84）：展示清零标注，不显示旧金额
    const stale = charge({ status: 'VOID', splitStatus: 'CONFIRMED' })
    expect(isChargeVoid(stale)).toBe(true)
    expect(isChargeSplitPending(stale)).toBe(false)
    expect(chargeSplitStatusLabel(stale)).toBe('已作废')
    expect(chargeSplitMoneyText(stale, 'selfPayAmount')).toBe('¥0.00')
    expect(chargeSplitMoneyText(stale, 'reimbursableAmount')).toBe('¥0.00')

    // 后端新口径 splitStatus=VOID、金额已清零
    const cleared = charge({ status: 'VOID', splitStatus: 'VOID', selfPayAmount: 0, reimbursableAmount: 0 })
    expect(chargeSplitStatusLabel(cleared)).toBe('已作废')
    expect(chargeSplitMoneyText(cleared, 'selfPayAmount')).toBe('¥0.00')
  })

  it('excludes void split amounts from derived summary', () => {
    const legacyAccount = account({
      selfPayAmount: undefined, reimbursableAmount: undefined,
      pendingSplitAmount: undefined, categories: undefined, daily: undefined,
    })
    const summary = buildChargeSplitSummary(legacyAccount, [
      charge(),
      charge({ chargeId: '6002', status: 'VOID', amount: 280, selfPayAmount: 56, reimbursableAmount: 224 }),
    ])
    expect(summary.selfPayAmount).toBe(36)
    expect(summary.reimbursableAmount).toBe(84)
    expect(summary.categories).toHaveLength(1)
    expect(summary.categories[0].amount).toBe(120)
    expect(summary.daily).toHaveLength(1)
    expect(summary.daily[0].amount).toBe(120)
  })
})

describe('账户拆分汇总（分类/日构成）', () => {
  it('uses backend categories/daily and flags partially pending rows', () => {
    const summary = buildChargeSplitSummary(account(), [charge()])
    expect(summary.insuranceLabel).toBe('职工医保')
    expect(summary.selfPayAmount).toBe(60)
    expect(summary.reimbursableAmount).toBe(140)
    expect(summary.pendingSplitAmount).toBe(120)
    expect(summary.categories).toHaveLength(2)
    expect(summary.categories[0]).toMatchObject({
      categoryLabel: '床位费', amount: 120, selfPayAmount: 36, reimbursableAmount: 84, count: 1, hasPending: false,
    })
    // 药品费自付+报销(80) < 分类金额(200)：含待确认部分
    expect(summary.categories[1]).toMatchObject({ categoryLabel: '药品费', count: 2, hasPending: true })
    // 日构成按日期升序，缺失拆分金额保留 null（待确认）
    expect(summary.daily.map((row) => row.chargeDate)).toEqual(['2026-12-21', '2026-12-22'])
    expect(summary.daily[1]).toMatchObject({ amount: 200, selfPayAmount: null, hasPending: true })
  })

  it('derives categories/daily/pending from charge rows when the account lacks new fields', () => {
    const legacyAccount = account({
      insuranceType: undefined, selfPayAmount: undefined, reimbursableAmount: undefined,
      pendingSplitAmount: undefined, categories: undefined, daily: undefined,
    })
    const charges = [
      charge(),
      charge({
        chargeId: '6002', category: 'DRUG', categoryLabel: '药品费', itemName: '抗生素',
        amount: 200, chargeDate: '2026-12-22',
        splitStatus: 'PENDING_INSURANCE', selfPayAmount: null, reimbursableAmount: null,
      }),
      charge({ chargeId: '6003', status: 'VOID', amount: 999 }),
    ]
    const summary = buildChargeSplitSummary(legacyAccount, charges)
    expect(summary.insuranceLabel).toBe('职工医保')
    expect(summary.selfPayAmount).toBe(36)
    expect(summary.reimbursableAmount).toBe(84)
    expect(summary.pendingSplitAmount).toBe(200)
    expect(summary.pendingCount).toBe(1)
    expect(summary.categories).toEqual([
      expect.objectContaining({ categoryLabel: '药品费', amount: 200, count: 1, selfPayAmount: null, hasPending: true }),
      expect.objectContaining({ categoryLabel: '床位费', amount: 120, count: 1, selfPayAmount: 36, hasPending: false }),
    ])
    expect(summary.daily.map((row) => row.chargeDate)).toEqual(['2026-12-21', '2026-12-22'])
    expect(summary.daily[1]).toMatchObject({ amount: 200, reimbursableAmount: null, hasPending: true })
  })

  it('treats a fully legacy payload as all-pending without crashing', () => {
    const legacyAccount = account({
      insuranceType: null, selfPayAmount: null, reimbursableAmount: null,
      pendingSplitAmount: null, categories: null, daily: null,
    })
    const legacyCharge = charge({
      category: undefined, categoryLabel: undefined, selfPayAmount: undefined,
      reimbursableAmount: undefined, insuranceType: undefined, splitStatus: undefined,
    })
    const summary = buildChargeSplitSummary(legacyAccount, [legacyCharge])
    expect(summary.insuranceLabel).toBe('未知')
    expect(summary.selfPayAmount).toBeNull()
    expect(summary.reimbursableAmount).toBeNull()
    expect(summary.pendingSplitAmount).toBe(120)
    expect(summary.categories[0]).toMatchObject({ categoryLabel: '床位费', hasPending: true })
  })

  it('returns an empty, non-crashing summary when there is no account or charge data', () => {
    const summary = buildChargeSplitSummary(null, [])
    expect(summary.insuranceLabel).toBe('未知')
    expect(summary.selfPayAmount).toBeNull()
    expect(summary.pendingSplitAmount).toBeNull()
    expect(summary.categories).toEqual([])
    expect(summary.daily).toEqual([])
  })
})

describe('DischargeSettlementView 医保拆分展示边界', () => {
  it('renders insurance/category/daily/pending sections without English codes, keeping adjust/void flow', () => {
    const view = readFileSync(new URL('../views/DischargeSettlementView.vue', import.meta.url), 'utf8')
    for (const token of [
      '医保类型', '医保报销金额', '自付金额', '待确认拆分金额',
      '费用分类明细', '日费用构成', '费用分类',
      'buildChargeSplitSummary', 'chargeSplitMoneyText', 'splitMoneyText',
      'chargeRowCategoryLabel', 'chargeSplitStatusLabel',
      // 调整/作废权限与流程不变
      'visibility.canMutateCharge(row)', 'openAdjust(row)', 'openVoid(row)',
    ]) {
      expect(view, `DischargeSettlementView 缺少 ${token}`).toContain(token)
    }
    // 英文状态码/医保编码不上 UI
    for (const code of ['PENDING_INSURANCE', 'EMPLOYEE_MI', 'RESIDENT_MI', 'CROSS_PROVINCE', 'splitRuleSource']) {
      expect(view.includes(code), `view should not render ${code}`).toBe(false)
    }
    expect(view.includes("from '@/api")).toBe(false)
  })
})
