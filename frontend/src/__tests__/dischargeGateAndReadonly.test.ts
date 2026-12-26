import { readFileSync } from 'node:fs'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import * as encounterApi from '../api/encounters'
import type { Encounter } from '../api/encounters'
import type { AccountSummary, ChargeItem, DischargeProcess } from '../api/discharge'
import { dischargeGateIssues } from '../components/discharge/dischargeGate'
import { filterDischargePatientCards } from '../components/discharge/dischargePatientCards'
import { dischargeActionVisibility, useDischarge } from '../composables/useDischarge'
import { rolePermissions } from '../composables/useRolePermissions'
import { useAuthStore } from '../stores/auth'

function encounter(overrides: Partial<Encounter> = {}): Encounter {
  return {
    encounterId: '5001',
    inpatientNo: 'IP-5001',
    applicationId: '4001',
    patientId: '10001',
    status: 'IN_HOSPITAL',
    admittingDepartmentId: '1001',
    wardId: 'W01',
    bedId: 'B101',
    admissionType: 'INTERNAL',
    version: 1,
    createdAt: '2026-12-21T00:00:00Z',
    ...overrides,
  }
}

function discharge(overrides: Partial<DischargeProcess> = {}): DischargeProcess {
  return {
    dischargeId: '9001',
    dischargeNo: 'DC-9001',
    encounterId: '5001',
    status: 'PLANNED',
    plannedDischargeDate: '2026-12-21',
    initiatedBy: '2001',
    initiatedAt: null,
    dischargeSummaryRecordId: null,
    settlementNo: null,
    payOrderNo: null,
    payerUserId: null,
    settlementAmount: null,
    settlementStatus: 'UNSETTLED',
    completedAt: null,
    cancelReason: null,
    dischargeType: 'IMPROVED',
    debtWarning: false,
    drgHint: null,
    followUpOwner: null,
    followUpPhone: null,
    consentDocRef: null,
    version: 0,
    ...overrides,
  }
}

function account(overrides: Partial<AccountSummary> = {}): AccountSummary {
  return {
    encounterId: '5001',
    inpatientNo: 'IP-5001',
    occurredAmount: 120,
    settledAmount: 0,
    outstandingAmount: 120,
    settlementStatus: 'UNSETTLED',
    payOrderNo: null,
    payStatus: null,
    source: 'LOCAL',
    lastSyncedAt: '2026-12-21T01:00:00Z',
    ...overrides,
  }
}

function charge(overrides: Partial<ChargeItem> = {}): ChargeItem {
  return {
    chargeId: '6001',
    encounterId: '5001',
    chargeKey: 'BED:5001:2026-12-21',
    sourceType: 'BED_DAILY',
    sourceId: 'B101',
    itemCode: 'BED',
    itemName: '床位费',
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
    ...overrides,
  }
}

const baseGate = {
  encounterStatus: 'IN_HOSPITAL',
  discharge: discharge(),
  account: account(),
  charges: [charge()],
  summarySigned: true,
  summaryStatus: 'SIGNED',
  openOrderCount: 0,
}

describe('出院门禁缺项提示（低项 2）', () => {
  it('未结算时只提示未结算，不误报未缴费', () => {
    const issues = dischargeGateIssues(baseGate)
    expect(issues.map((item) => item.code)).toEqual(['UNSETTLED'])
    expect(issues[0].message).toContain('未结算')
    expect(issues[0].message).not.toContain('未缴费')
  })

  it('已提交结算未付款时提示已结算未缴费，不误报未结算', () => {
    const issues = dischargeGateIssues({
      ...baseGate,
      discharge: discharge({
        status: 'SETTLEMENT_PENDING',
        settlementNo: 'SET-1',
        payOrderNo: 'PAY-1',
        settlementAmount: 120,
        settlementStatus: 'SETTLING',
      }),
      account: account({ settlementStatus: 'SETTLING', payOrderNo: 'PAY-1', payStatus: 'PENDING_PAYMENT' }),
      charges: [charge({ status: 'SUBMITTED', settlementNo: 'SET-1', payOrderNo: 'PAY-1' })],
    })
    expect(issues.map((item) => item.code)).toEqual(['UNPAID'])
    expect(issues[0].message).toContain('已结算')
    expect(issues[0].message).toContain('未缴费')
  })

  it('小结草稿未签字与未创建小结分别提示，且与未结算同时列出实际缺项', () => {
    const unsigned = dischargeGateIssues({ ...baseGate, summarySigned: false, summaryStatus: 'DRAFT' })
    expect(unsigned.map((item) => item.code)).toEqual(['SUMMARY_UNSIGNED', 'UNSETTLED'])
    expect(unsigned[0].message).toContain('未签字')

    const missing = dischargeGateIssues({ ...baseGate, summarySigned: false, summaryStatus: null })
    expect(missing[0].code).toBe('SUMMARY_MISSING')
    expect(missing[0].message).toContain('尚未创建')
    expect(missing[0].message).not.toContain('未签字（')
  })

  it('已缴费且小结已签字时无门禁缺项；零费用未提交确认时提示未结算', () => {
    expect(dischargeGateIssues({
      ...baseGate,
      discharge: discharge({
        status: 'SETTLEMENT_PENDING',
        settlementNo: 'SET-1',
        payOrderNo: 'PAY-1',
        settlementAmount: 120,
        settlementStatus: 'SETTLING',
      }),
      account: account({ settlementStatus: 'SETTLING', payOrderNo: 'PAY-1', payStatus: 'PAID' }),
      charges: [charge({ status: 'SUBMITTED', settlementNo: 'SET-1', payOrderNo: 'PAY-1' })],
    })).toEqual([])

    const zero = dischargeGateIssues({ ...baseGate, charges: [] })
    expect(zero.map((item) => item.code)).toEqual(['UNSETTLED'])
    expect(zero[0].message).toContain('尚未提交结算')
  })
})

describe('已出院结算只读查询（低项 4）', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    const auth = useAuthStore()
    auth.setSession({ userId: '2001', username: 'resident', roles: ['RESIDENT'], token: 'tok' })
    vi.restoreAllMocks()
  })

  it('患者卡片可按已出院筛选', () => {
    const rows = [
      encounter(),
      encounter({ encounterId: '5002', inpatientNo: 'IP-5002', status: 'DISCHARGED', bedId: null }),
    ]
    expect(filterDischargePatientCards(rows, { status: 'DISCHARGED' }).map((row) => row.encounterId))
      .toEqual(['5002'])
    expect(filterDischargePatientCards(rows, { status: 'IN_HOSPITAL' }).map((row) => row.encounterId))
      .toEqual(['5001'])
  })

  it('loadEncounters 同时加载在院与已出院患者（去重，在院在前）', async () => {
    const fetchSpy = vi.spyOn(encounterApi, 'fetchEncounters').mockImplementation(async (query) => {
      const items = query?.status === 'DISCHARGED'
        ? [encounter({ encounterId: '5002', status: 'DISCHARGED', bedId: null })]
        : [encounter()]
      return { items, page: 1, size: 50, total: items.length, pages: 1 }
    })
    const vm = useDischarge()
    await vm.loadEncounters()
    expect(fetchSpy.mock.calls.map(([query]) => query?.status)).toEqual(['IN_HOSPITAL', 'PENDING_DISCHARGE', 'DISCHARGED'])
    expect(vm.encounters.value.map((row) => row.encounterId)).toEqual(['5001', '5002'])
  })

  it('已出院患者所有写入口不可见/不可用，含费用调整作废', () => {
    const vis = dischargeActionVisibility(
      rolePermissions(['RESIDENT']),
      encounter({ status: 'DISCHARGED', bedId: null }),
      discharge({ status: 'COMPLETED', settlementStatus: 'SETTLED', settlementNo: 'SET-1', payOrderNo: 'PAY-1', settlementAmount: 120 }),
      account({ settlementStatus: 'SETTLED', payOrderNo: 'PAY-1', payStatus: 'PAID' }),
      [charge({ status: 'UNBILLED' })],
    )
    expect(vis.canInitiate).toBe(false)
    expect(vis.canGenerateCharges).toBe(false)
    expect(vis.canSubmitCharges).toBe(false)
    expect(vis.canComplete).toBe(false)
    expect(vis.canCancel).toBe(false)
    expect(vis.canMutateCharge({ status: 'UNBILLED' })).toBe(false)
  })

  it('结算页提供已出院筛选、只读提示与门禁缺项展示', () => {
    const view = readFileSync(new URL('../views/DischargeSettlementView.vue', import.meta.url), 'utf8')
    expect(view).toContain('dischargeGateIssues')
    expect(view).toContain('已出院（只读）')
    expect(view).toContain('只读查看结算明细')
    expect(view).toContain('暂不能完成出院')
  })
})
