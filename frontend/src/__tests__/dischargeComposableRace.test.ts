import { readFileSync } from 'node:fs'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import * as dischargeApi from '../api/discharge'
import type {
  AccountSummary,
  ChargeItem,
  ChargeSubmitResult,
  DischargeProcess,
} from '../api/discharge'
import * as encounterApi from '../api/encounters'
import type { Encounter } from '../api/encounters'
import * as emrApi from '../api/emr'
import * as orderApi from '../api/orders'
import { ApiError } from '../api/client'
import {
  dischargeActionVisibility,
  useDischarge,
  validateAdjustChargeInput,
  validatePayerUserId,
} from '../composables/useDischarge'
import { rolePermissions } from '../composables/useRolePermissions'
import { useAuthStore } from '../stores/auth'

function deferred<T>() {
  let resolve: (value: T) => void = () => undefined
  let reject: (reason?: unknown) => void = () => undefined
  const promise = new Promise<T>((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
}

function page<T>(items: T[]) {
  return { items, page: 1, size: 50, total: items.length, pages: 1 }
}

function encounter(id: string, overrides: Partial<Encounter> = {}): Encounter {
  return {
    encounterId: id,
    inpatientNo: `IP-${id}`,
    applicationId: `APP-${id}`,
    patientId: `P-${id}`,
    status: 'IN_HOSPITAL',
    admittingDepartmentId: '1001',
    wardId: 'W01',
    bedId: `B-${id}`,
    admissionType: 'INTERNAL',
    version: 1,
    createdAt: '2026-12-21T00:00:00Z',
    ...overrides,
  }
}

function dischargeOf(
  encounterId: string,
  overrides: Partial<DischargeProcess> = {},
): DischargeProcess {
  return {
    dischargeId: `D-${encounterId}`,
    dischargeNo: `DC-${encounterId}`,
    encounterId,
    status: 'PLANNED',
    plannedDischargeDate: '2026-12-21',
    initiatedBy: '2001',
    initiatedAt: '2026-12-21T01:00:00Z',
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

function chargeOf(encounterId: string, overrides: Partial<ChargeItem> = {}): ChargeItem {
  return {
    chargeId: `C-${encounterId}`,
    encounterId,
    chargeKey: `BED:${encounterId}:2026-12-21`,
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
    version: 2,
    category: 'BED',
    categoryLabel: '床位费',
    selfPayAmount: 36,
    reimbursableAmount: 84,
    insuranceType: 'EMPLOYEE_MI',
    splitStatus: 'SPLIT',
    splitRuleSource: 'LOCAL_RULE',
    ...overrides,
  }
}

function accountOf(encounterId: string, overrides: Partial<AccountSummary> = {}): AccountSummary {
  return {
    encounterId,
    inpatientNo: `IP-${encounterId}`,
    occurredAmount: 120,
    settledAmount: 0,
    outstandingAmount: 120,
    settlementStatus: 'UNSETTLED',
    payOrderNo: null,
    payStatus: null,
    source: 'LOCAL',
    lastSyncedAt: '2026-12-21T01:00:00Z',
    insuranceType: 'EMPLOYEE_MI',
    selfPayAmount: 36,
    reimbursableAmount: 84,
    pendingSplitAmount: 0,
    categories: [
      { category: 'BED', categoryLabel: '床位费', amount: 120, selfPayAmount: 36, reimbursableAmount: 84, count: 1 },
    ],
    daily: [{ chargeDate: '2026-12-21', amount: 120, selfPayAmount: 36, reimbursableAmount: 84 }],
    ...overrides,
  }
}

function submitResult(encounterId: string): ChargeSubmitResult {
  return {
    encounterId,
    batchNo: `SET-${encounterId}`,
    submittedCount: 1,
    totalAmount: 120,
    status: 'SUBMITTED',
    submittedAt: '2026-12-21T02:00:00Z',
    payOrderNo: `PAY-${encounterId}`,
    bizOrderNo: `SET-${encounterId}`,
  }
}

interface Snapshot {
  discharge: DischargeProcess | null
  charges: ChargeItem[]
  account: AccountSummary
  summarySigned?: boolean
  openOrders?: number
}

function mockSnapshots(snapshots: Record<string, Snapshot>) {
  vi.spyOn(dischargeApi, 'fetchEncounterDischarge').mockImplementation(
    async (encounterId) => snapshots[encounterId]?.discharge ?? null,
  )
  vi.spyOn(dischargeApi, 'fetchCharges').mockImplementation(async (encounterId) => (
    page(snapshots[encounterId]?.charges ?? [])
  ))
  vi.spyOn(dischargeApi, 'fetchAccount').mockImplementation(async (encounterId) => (
    snapshots[encounterId]?.account ?? accountOf(encounterId)
  ))
  vi.spyOn(emrApi, 'fetchInpatientRecords').mockImplementation(async (encounterId) => (
    page([{
      recordType: 'DISCHARGE',
      status: snapshots[encounterId]?.summarySigned === false ? 'DRAFT' : 'SIGNED',
    }]) as never
  ))
  vi.spyOn(orderApi, 'fetchOrders').mockImplementation(async (encounterId) => {
    const count = snapshots[encounterId]?.openOrders ?? 0
    return page(Array.from({ length: count }, () => ({ status: 'ACTIVE' }))) as never
  })
}

function apiError(code: number, message: string): ApiError {
  return new ApiError({ code, message, traceId: `trace-${code}`, timestamp: '2026-12-21T02:00:00Z' })
}

beforeEach(() => {
  setActivePinia(createPinia())
  const auth = useAuthStore()
  auth.setSession({ userId: '2001', username: 'resident', roles: ['RESIDENT'], token: 'tok-res' })
  vi.restoreAllMocks()
})

describe('useDischarge race and boundary regressions', () => {
  it('drops stale patient loads and stale failures when switching encounters', async () => {
    vi.spyOn(encounterApi, 'fetchEncounters').mockResolvedValue(page([
      encounter('A'),
      encounter('B'),
      encounter('C'),
      encounter('D'),
    ]))
    const snapshots: Record<string, Snapshot> = {
      A: { discharge: dischargeOf('A'), charges: [chargeOf('A')], account: accountOf('A') },
      B: { discharge: dischargeOf('B', { status: 'SETTLEMENT_PENDING' }), charges: [chargeOf('B')], account: accountOf('B') },
      C: { discharge: dischargeOf('C'), charges: [chargeOf('C')], account: accountOf('C') },
      D: { discharge: dischargeOf('D'), charges: [chargeOf('D')], account: accountOf('D') },
    }
    mockSnapshots(snapshots)
    const slowA = deferred<DischargeProcess | null>()
    const slowC = deferred<DischargeProcess | null>()
    const baseImpl = async (encounterId: string) => snapshots[encounterId]?.discharge ?? null
    vi.spyOn(dischargeApi, 'fetchEncounterDischarge').mockImplementation((encounterId) => {
      if (encounterId === 'A') {
        return slowA.promise
      }
      if (encounterId === 'C') {
        return slowC.promise
      }
      return baseImpl(encounterId)
    })

    const vm = useDischarge()
    await vm.loadEncounters()

    const loadA = vm.selectEncounter('A')
    const loadB = vm.selectEncounter('B')
    await loadB
    expect(vm.selectedEncounterId.value).toBe('B')
    expect(vm.discharge.value?.dischargeId).toBe('D-B')
    slowA.resolve(dischargeOf('A'))
    await loadA
    expect(vm.selectedEncounterId.value).toBe('B')
    expect(vm.discharge.value?.dischargeId).toBe('D-B')
    expect(vm.charges.value[0]?.chargeId).toBe('C-B')

    const loadC = vm.selectEncounter('C')
    await vm.selectEncounter('D')
    expect(vm.discharge.value?.dischargeId).toBe('D-D')
    slowC.reject(apiError(50010, '旧患者加载超时'))
    await loadC
    expect(vm.selectedEncounterId.value).toBe('D')
    expect(vm.discharge.value?.dischargeId).toBe('D-D')
    expect(vm.errorMessage.value).toBe('')
    expect(vm.lastErrorCode.value).toBeNull()
  })

  it('does not let a stale write failure pollute the new patient error state', async () => {
    vi.spyOn(encounterApi, 'fetchEncounters').mockResolvedValue(page([encounter('A'), encounter('B')]))
    mockSnapshots({
      A: { discharge: dischargeOf('A'), charges: [chargeOf('A')], account: accountOf('A') },
      B: { discharge: dischargeOf('B', { version: 3 }), charges: [chargeOf('B')], account: accountOf('B') },
    })
    const pendingSubmit = deferred<ChargeSubmitResult>()
    vi.spyOn(dischargeApi, 'submitCharges').mockReturnValue(pendingSubmit.promise)

    const vm = useDischarge()
    await vm.loadEncounters()
    await vm.selectEncounter('A')
    const write = vm.submitCharges('88001')
    await vm.selectEncounter('B')
    pendingSubmit.reject(apiError(50005, '旧患者结算状态冲突'))
    const result = await write

    expect(result).toBeNull()
    expect(vm.selectedEncounterId.value).toBe('B')
    expect(vm.discharge.value?.version).toBe(3)
    expect(vm.lastErrorCode.value).toBeNull()
    expect(vm.errorMessage.value).not.toContain('50005')
    expect(vm.errorMessage.value).toBe('')
  })

  it('reuses the H-07 idempotency key after failure and rotates it after success', async () => {
    vi.spyOn(encounterApi, 'fetchEncounters').mockResolvedValue(page([encounter('A')]))
    mockSnapshots({
      A: { discharge: dischargeOf('A'), charges: [chargeOf('A')], account: accountOf('A') },
    })
    const submit = vi.spyOn(dischargeApi, 'submitCharges')
      .mockRejectedValueOnce(apiError(50010, '缴费服务超时'))
      .mockResolvedValueOnce(submitResult('A'))
      .mockResolvedValueOnce(submitResult('A'))

    const vm = useDischarge()
    await vm.loadEncounters()
    await vm.selectEncounter('A')

    expect(await vm.submitCharges('88001')).toBeNull()
    expect(vm.lastErrorCode.value).toBe(50010)
    expect(vm.errorMessage.value).toContain('缴费服务超时')
    expect(vm.errorMessage.value).not.toMatch(/50010|REFUND_PENDING/)

    const firstKey = String(submit.mock.calls[0]?.[2] ?? '')
    const accepted = await vm.submitCharges('88001')
    const secondKey = String(submit.mock.calls[1]?.[2] ?? '')
    expect(accepted?.batchNo).toBe('SET-A')
    expect(secondKey).toBe(firstKey)
    expect(firstKey.length).toBeGreaterThanOrEqual(1)
    expect(firstKey.length).toBeLessThanOrEqual(64)

    await vm.submitCharges('88001')
    const thirdKey = String(submit.mock.calls[2]?.[2] ?? '')
    expect(thirdKey).not.toBe(firstKey)
  })

  it('rejects self or malformed payers before calling H-07', async () => {
    vi.spyOn(encounterApi, 'fetchEncounters').mockResolvedValue(page([encounter('A')]))
    mockSnapshots({
      A: { discharge: dischargeOf('A'), charges: [chargeOf('A')], account: accountOf('A') },
    })
    const submit = vi.spyOn(dischargeApi, 'submitCharges').mockResolvedValue(submitResult('A'))

    const vm = useDischarge()
    await vm.loadEncounters()
    await vm.selectEncounter('A')

    expect(validatePayerUserId('2001', '2001')).not.toBeNull()
    expect(validatePayerUserId('02001', '2001')).not.toBeNull()
    expect(await vm.submitCharges('2001')).toBeNull()
    expect(await vm.submitCharges('02001')).toBeNull()
    expect(submit).not.toHaveBeenCalled()
    expect(vm.lastErrorCode.value).toBe(50001)
    expect(vm.errorMessage.value).toBeTruthy()
    expect(vm.errorMessage.value).not.toContain('50001')
  })

  it('guards H-09/H-10 optimistic versions and validates adjust amounts locally', async () => {
    vi.spyOn(encounterApi, 'fetchEncounters').mockResolvedValue(page([encounter('A')]))
    mockSnapshots({
      A: { discharge: dischargeOf('A'), charges: [chargeOf('A')], account: accountOf('A') },
    })
    const voidCall = vi.spyOn(dischargeApi, 'voidCharge')
      .mockRejectedValueOnce(apiError(50007, '费用版本已变化'))
      .mockResolvedValueOnce(chargeOf('A', { status: 'VOID', version: 3 }))
    const adjustCall = vi.spyOn(dischargeApi, 'adjustCharge')
      .mockRejectedValueOnce(apiError(50007, '费用版本已变化'))
      .mockResolvedValueOnce(chargeOf('A', { amount: 21, version: 3 }))

    const vm = useDischarge()
    await vm.loadEncounters()
    await vm.selectEncounter('A')

    expect(await vm.voidCharge('C-A', '重复计费', 2)).toBeNull()
    expect(vm.lastErrorCode.value).toBe(50007)
    expect(vm.errorMessage.value).toContain('费用版本已变化')
    expect(vm.errorMessage.value).not.toContain('50007')
    const firstVoidKey = String(voidCall.mock.calls[0]?.[2] ?? '')
    const voided = await vm.voidCharge('C-A', '重复计费', 2)
    const retriedVoidKey = String(voidCall.mock.calls[1]?.[2] ?? '')
    expect(retriedVoidKey).toBe(firstVoidKey)
    expect(voided?.status).toBe('VOID')

    expect(validateAdjustChargeInput({ quantity: '2', unitPrice: '10.00', amount: '25.00' })).not.toBeNull()
    expect(validateAdjustChargeInput({ quantity: '2', unitPrice: '10.00', amount: '20.00' })).toBeNull()
    expect(await vm.adjustCharge('C-A', {
      quantity: '2', unitPrice: '10.00', amount: '25.00', reason: '金额不符', version: 2,
    })).toBeNull()
    expect(adjustCall).not.toHaveBeenCalled()
    expect(vm.lastErrorCode.value).toBe(50001)
    expect(vm.errorMessage.value).toBeTruthy()
    expect(vm.errorMessage.value).not.toContain('50001')

    expect(await vm.adjustCharge('C-A', {
      quantity: '2', unitPrice: '10.50', amount: '21.00', reason: '补录', version: 2,
    })).toBeNull()
    expect(vm.lastErrorCode.value).toBe(50007)
    expect(vm.errorMessage.value).toContain('费用版本已变化')
    expect(vm.errorMessage.value).not.toContain('50007')
    const firstAdjustKey = String(adjustCall.mock.calls[0]?.[2] ?? '')
    const adjusted = await vm.adjustCharge('C-A', {
      quantity: '2', unitPrice: '10.50', amount: '21.00', reason: '补录', version: 2,
    })
    const retriedAdjustKey = String(adjustCall.mock.calls[1]?.[2] ?? '')
    expect(retriedAdjustKey).toBe(firstAdjustKey)
    expect(adjusted?.amount).toBe(21)
    expect(firstAdjustKey.length).toBeLessThanOrEqual(64)
  })

  it('computes discharge visibility for refund pending, zero settled and pending payment', () => {
    const resident = rolePermissions(['RESIDENT'])
    const headNurse = rolePermissions(['HEAD_NURSE'])
    const enc = encounter('A')
    const activeDischarge = dischargeOf('A', {
      status: 'SETTLEMENT_PENDING',
      settlementNo: 'SET-1',
      payOrderNo: 'PAY-1',
      settlementStatus: 'SETTLING',
      settlementAmount: 120,
    })
    const pendingAccount = accountOf('A', { payStatus: 'PENDING_PAYMENT', payOrderNo: 'PAY-1' })

    const refundVis = dischargeActionVisibility(
      headNurse,
      enc,
      activeDischarge,
      { ...pendingAccount, payStatus: 'PAID' },
      [chargeOf('A', { status: 'REFUND_PENDING' })],
    )
    expect(refundVis.canComplete).toBe(false)
    expect(refundVis.canCancel).toBe(true)
    expect(refundVis.canSubmitCharges).toBe(false)
    expect(refundVis.canGenerateCharges).toBe(true)
    expect(refundVis.canMutateCharge({ status: 'UNBILLED' })).toBe(true)
    expect(refundVis.canMutateCharge({ status: 'SUBMITTED' })).toBe(false)

    const pendingVis = dischargeActionVisibility(
      headNurse,
      enc,
      activeDischarge,
      pendingAccount,
      [chargeOf('A', { status: 'SUBMITTED' })],
    )
    expect(pendingVis.canComplete).toBe(false)
    expect(pendingVis.canCancel).toBe(false)

    const paidVis = dischargeActionVisibility(
      headNurse,
      enc,
      activeDischarge,
      { ...pendingAccount, payStatus: 'PAID' },
      [chargeOf('A', { status: 'SUBMITTED' })],
    )
    expect(paidVis.canComplete).toBe(true)
    expect(paidVis.canCancel).toBe(true)

    const zeroDischarge = dischargeOf('A', {
      status: 'SETTLEMENT_PENDING',
      settlementNo: 'SET-0',
      settlementAmount: 0,
      settlementStatus: 'SETTLED',
      payOrderNo: null,
    })
    const zeroVis = dischargeActionVisibility(
      resident,
      enc,
      zeroDischarge,
      accountOf('A', { settlementStatus: 'SETTLED' }),
      [],
    )
    expect(zeroVis.canComplete).toBe(true)
    expect(zeroVis.canCancel).toBe(true)

    const before = dischargeActionVisibility(resident, enc, null, accountOf('A'), [])
    expect(before.canInitiate).toBe(true)
    expect(before.canGenerateCharges).toBe(true)
    expect(before.canSubmitCharges).toBe(false)
    expect(before.canComplete).toBe(false)
    expect(before.canCancel).toBe(false)
    expect(headNurse.canInitiateDischarge).toBe(false)
  })
})

describe('DischargeSettlementView static boundaries', () => {
  it('stays on View -> useDischarge and avoids direct api imports or banned UI features', () => {
    const source = readFileSync(new URL('../views/DischargeSettlementView.vue', import.meta.url), 'utf8')
    expect(source.includes("from '@/api") || source.includes('from "@/api')).toBe(false)
    expect(source.includes("from '@/api/client'")).toBe(false)
    expect(source).toContain('useDischarge()')
    expect(source).toContain('= useRolePermissions()')
    // Phase 3 起结算页展示医保拆分，'医保' 不再禁用；其余禁用项保留
    for (const banned of ['预交金', '统筹', '个账', '试算', '二维码', 'Webhook', 'webhook', '删除']) {
      expect(source.includes(banned), `view should not mention ${banned}`).toBe(false)
    }
    expect(source).not.toMatch(/settlementStatus\s*[:=]\s*'SETTLED'/)
    expect(source).toContain('刷新付款状态')
    expect(source).toContain('公共收银台')
    expect(source).toContain('/emr')
    expect(source).toContain('/orders')
  })

  it('registers the /discharge route and clinical navigation entry', () => {
    const routerSource = readFileSync(new URL('../router/index.ts', import.meta.url), 'utf8')
    const shellSource = readFileSync(new URL('../components/AppShell.vue', import.meta.url), 'utf8')
    expect(routerSource).toContain("path: '/discharge'")
    expect(routerSource).toContain("title: '出院准备与结算'")
    expect(shellSource).toContain('index="/discharge"')
    expect(shellSource).toContain('出院准备与结算')
  })
})
