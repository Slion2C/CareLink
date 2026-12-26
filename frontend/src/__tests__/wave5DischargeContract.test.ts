import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { AxiosError, type AxiosHeaders, type InternalAxiosRequestConfig } from 'axios'
import { routes, applyAuthGuards } from '../router'
import { useAuthStore } from '../stores/auth'
import { rolePermissions } from '../composables/useRolePermissions'
import { ApiError, http, resetApiClientForTests, setTokenProvider } from '../api/client'
import { InpatientErrorCode } from '../types/api'
import {
  dischargeActionVisibility,
  formatDischargeError,
  useDischarge,
  validatePayerUserId,
} from '../composables/useDischarge'
import type { AccountSummary, ChargeItem, DischargeProcess } from '../api/discharge'
import type { Encounter } from '../api/encounters'

/**
 * AGY T5B（Issue #13）出院准备与结算前端路由、7 角色 RBAC、付款人防线、
 * 出院门禁状态机、错误码提示及联调场景 5/6 端到端红灯契约测试（严禁 Grok 删改断言）。
 */

function sampleEncounter(overrides: Partial<Encounter> = {}): Encounter {
  return {
    encounterId: '5001',
    inpatientNo: 'IP202612210001',
    applicationId: '4001',
    patientId: '10001',
    status: 'IN_HOSPITAL',
    admittingDepartmentId: '1001',
    wardId: 'W01',
    roomId: 'R101',
    bedId: 'B101',
    admissionType: 'INTERNAL',
    version: 1,
    createdAt: '2026-12-21T00:00:00Z',
    ...overrides,
  }
}

function sampleDischarge(overrides: Partial<DischargeProcess> = {}): DischargeProcess {
  return {
    dischargeId: '9001',
    dischargeNo: 'DC202612210001',
    encounterId: '5001',
    status: 'PLANNED',
    plannedDischargeDate: '2026-12-21',
    initiatedBy: '3001',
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

function sampleAccount(overrides: Partial<AccountSummary> = {}): AccountSummary {
  return {
    encounterId: '5001',
    inpatientNo: 'IP202612210001',
    occurredAmount: 200,
    settledAmount: 0,
    outstandingAmount: 200,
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

function sampleCharge(overrides: Partial<ChargeItem> = {}): ChargeItem {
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
    splitStatus: 'SPLIT',
    splitRuleSource: 'LOCAL_RULE',
    ...overrides,
  }
}

function okEnvelope(config: InternalAxiosRequestConfig, data: unknown, status = 200) {
  return {
    data: {
      code: 200,
      message: '成功',
      data,
      traceId: 'tr-t5b-ok',
      timestamp: '2026-12-21T02:00:00Z',
    },
    status,
    statusText: 'OK',
    headers: {},
    config,
  }
}

function errEnvelope(config: InternalAxiosRequestConfig, httpStatus: number, code: number, message: string) {
  return new AxiosError(message, 'ERR_BAD_REQUEST', config, undefined, {
    data: {
      code,
      message,
      data: null,
      traceId: 'tr-t5b-err-' + code,
      timestamp: '2026-12-21T02:00:00Z',
    },
    status: httpStatus,
    statusText: 'Error',
    headers: {} as AxiosHeaders,
    config,
  })
}

describe('Wave 5 Discharge & Settlement Frontend Contract (T5B)', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  afterEach(() => {
    resetApiClientForTests()
    http.defaults.adapter = undefined
  })

  it('protects /discharge route by auth and clinical role boundaries', async () => {
    const router = createRouter({ history: createMemoryHistory(), routes })
    applyAuthGuards(router)

    await router.push('/discharge')
    await router.isReady()
    expect(router.currentRoute.value.path).toBe('/login')

    const auth = useAuthStore()
    auth.setSession({ userId: '2010', username: 'head_nurse', roles: ['HEAD_NURSE'], token: 'tok-hn' })
    await router.push('/discharge')
    expect(router.currentRoute.value.path).toBe('/discharge')

    auth.setSession({ userId: '2011', username: 'nurse', roles: ['NURSE'], token: 'tok-nurse' })
    await router.push('/discharge')
    expect(router.currentRoute.value.path).toBe('/discharge')

    auth.setSession({ userId: '9001', username: 'admin', roles: ['ADMIN'], token: 'tok-admin' })
    await router.push('/discharge')
    expect(router.currentRoute.value.path).toBe('/config')
  })

  it('enforces 7-role RBAC flags for discharge initiation, charge management, completion and cancellation', () => {
    const resident = rolePermissions(['RESIDENT'])
    expect(resident.canInitiateDischarge).toBe(true)
    expect(resident.canManageCharges).toBe(true)
    expect(resident.canCompleteDischarge).toBe(true)
    expect(resident.canCancelDischarge).toBe(true)

    const headNurse = rolePermissions(['HEAD_NURSE'])
    expect(headNurse.canInitiateDischarge).toBe(false)
    expect(headNurse.canManageCharges).toBe(true)
    expect(headNurse.canCompleteDischarge).toBe(true)
    expect(headNurse.canCancelDischarge).toBe(true)

    const nurse = rolePermissions(['NURSE'])
    expect(nurse.canInitiateDischarge).toBe(false)
    expect(nurse.canManageCharges).toBe(false)
    expect(nurse.canCompleteDischarge).toBe(false)
    expect(nurse.canCancelDischarge).toBe(false)

    const qc = rolePermissions(['QC_OFFICER'])
    expect(qc.canInitiateDischarge).toBe(false)
    expect(qc.canManageCharges).toBe(false)
    expect(qc.canCompleteDischarge).toBe(false)
    expect(qc.canCancelDischarge).toBe(false)

    const admin = rolePermissions(['ADMIN'])
    expect(admin.canInitiateDischarge).toBe(false)
    expect(admin.canManageCharges).toBe(false)
    expect(admin.canCompleteDischarge).toBe(false)
    expect(admin.canCancelDischarge).toBe(false)
  })

  it('rejects empty, leading-zero, non-ASCII and self-staff payerUserId', () => {
    expect(validatePayerUserId('', '2001')).not.toBeNull()
    expect(validatePayerUserId('02001', '2001')).not.toBeNull()
    expect(validatePayerUserId('abc123', '2001')).not.toBeNull()
    expect(validatePayerUserId('2001', '2001')).not.toBeNull()
    expect(validatePayerUserId('88001', '2001')).toBeNull()
  })

  it('enforces discharge state-machine visibility and error formatting for 50005/50008/50010', () => {
    const resident = rolePermissions(['RESIDENT'])
    const headNurse = rolePermissions(['HEAD_NURSE'])
    const enc = sampleEncounter()

    // 未发起出院：医生可发起、不可提交锁批/完成/取消
    const beforeInit = dischargeActionVisibility(resident, enc, null, sampleAccount(), [sampleCharge()])
    expect(beforeInit.canInitiate).toBe(true)
    expect(beforeInit.canSubmitCharges).toBe(false)
    expect(beforeInit.canComplete).toBe(false)
    expect(beforeInit.canCancel).toBe(false)

    // 已建单未付（PENDING_PAYMENT）：严禁前端允许撤销
    const pendingPay = sampleDischarge({
      status: 'SETTLEMENT_PENDING',
      settlementNo: 'SET-1',
      payOrderNo: 'PAY-1',
      settlementStatus: 'SETTLING',
      settlementAmount: 200,
    })
    const pendingAcc = sampleAccount({
      settlementStatus: 'SETTLING',
      payOrderNo: 'PAY-1',
      payStatus: 'PENDING_PAYMENT',
      source: 'LOCAL_WITH_PAYMENT',
    })
    const unpaidVis = dischargeActionVisibility(headNurse, enc, pendingPay, pendingAcc, [
      sampleCharge({ status: 'SUBMITTED', settlementNo: 'SET-1', payOrderNo: 'PAY-1' }),
    ])
    expect(unpaidVis.canCancel).toBe(false)
    expect(unpaidVis.canSubmitCharges).toBe(false)

    // 已付但存在 REFUND_PENDING：阻断完成出院
    const refundPendingVis = dischargeActionVisibility(
      headNurse,
      enc,
      pendingPay,
      { ...pendingAcc, payStatus: 'PAID' },
      [sampleCharge({ status: 'REFUND_PENDING', settlementNo: 'SET-1', payOrderNo: 'PAY-1' })],
    )
    expect(refundPendingVis.canComplete).toBe(false)
    expect(refundPendingVis.canCancel).toBe(true)

    // 已付无 REFUND_PENDING：允许完成出院与整单退费撤销
    const paidVis = dischargeActionVisibility(
      headNurse,
      enc,
      pendingPay,
      { ...pendingAcc, payStatus: 'PAID' },
      [sampleCharge({ status: 'SUBMITTED', settlementNo: 'SET-1', payOrderNo: 'PAY-1' })],
    )
    expect(paidVis.canComplete).toBe(true)
    expect(paidVis.canCancel).toBe(true)

    // 错误码语义格式化：面向用户展示友好中文，不暴露裸错误码或英文状态码
    const stateErr = formatDischargeError(new ApiError({
      code: InpatientErrorCode.STATE_CONFLICT,
      message: '出院小结尚未签名',
      traceId: 't1',
      timestamp: '2026-12-21T00:00:00Z',
    }))
    expect(stateErr).toContain('出院小结尚未签名')
    expect(stateErr).not.toContain('50005')

    const idemErr = formatDischargeError(new ApiError({
      code: InpatientErrorCode.IDEMPOTENCY_CONFLICT,
      message: '同一结算批次的付款人发生变化',
      traceId: 't2',
      timestamp: '2026-12-21T00:00:00Z',
    }))
    expect(idemErr).toContain('同一结算批次的付款人发生变化')
    expect(idemErr).not.toContain('50008')

    const extErr = formatDischargeError(new ApiError({
      code: InpatientErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE,
      message: '退款接口超时',
      traceId: 't3',
      timestamp: '2026-12-21T00:00:00Z',
    }))
    expect(extErr).toContain('退款接口超时')
    expect(extErr).toContain('退款处理中')
    expect(extErr).not.toMatch(/50010|REFUND_PENDING/)
  })

  it('executes Scenario 5 & Scenario 6 E2E flows with Idempotency-Key and without forging SETTLED', async () => {
    const auth = useAuthStore()
    auth.setSession({ userId: '2001', username: 'resident', roles: ['RESIDENT'], token: 'tok-res' })
    setTokenProvider(() => auth.token)

    let currentDischarge: DischargeProcess | null = null
    let payStatus: string | null = null
    let chargeStatus = 'UNBILLED'
    let failFirstRefund = true
    const seenWriteKeys: string[] = []

    http.defaults.adapter = async (config: InternalAxiosRequestConfig) => {
      const url = config.url ?? ''
      const method = (config.method ?? 'get').toUpperCase()
      if (method === 'POST') {
        const key = String(config.headers.get('Idempotency-Key') ?? '')
        expect(key.length).toBeGreaterThanOrEqual(1)
        expect(key.length).toBeLessThanOrEqual(64)
        seenWriteKeys.push(`${method} ${url}:${key}`)
      }
      if (method === 'GET' && url === '/encounters') {
        return okEnvelope(config, { items: [sampleEncounter()], page: 1, size: 50, total: 1, pages: 1 })
      }
      if (method === 'GET' && url === '/encounters/5001/discharge') {
        return okEnvelope(config, currentDischarge)
      }
      if (method === 'GET' && url === '/encounters/5001/charges') {
        return okEnvelope(config, {
          items: [sampleCharge({
            status: chargeStatus,
            settlementNo: currentDischarge?.settlementNo ?? null,
            payOrderNo: currentDischarge?.payOrderNo ?? null,
          })],
          page: 1,
          size: 50,
          total: 1,
          pages: 1,
        })
      }
      if (method === 'GET' && url === '/encounters/5001/account') {
        return okEnvelope(config, sampleAccount({
          settlementStatus: currentDischarge?.settlementStatus ?? 'UNSETTLED',
          payOrderNo: currentDischarge?.payOrderNo ?? null,
          payStatus,
          source: currentDischarge?.payOrderNo ? 'LOCAL_WITH_PAYMENT' : 'LOCAL',
        }))
      }
      if (method === 'GET' && url === '/encounters/5001/emr-records') {
        return okEnvelope(config, {
          items: [{ recordId: '7001', recordType: 'DISCHARGE', status: 'SIGNED' }],
          page: 1,
          size: 20,
          total: 1,
          pages: 1,
        })
      }
      if (method === 'GET' && url === '/encounters/5001/orders') {
        return okEnvelope(config, { items: [], page: 1, size: 50, total: 0, pages: 0 })
      }
      if (method === 'POST' && url === '/encounters/5001/discharge') {
        currentDischarge = sampleDischarge({ status: 'SETTLEMENT_PENDING' })
        return okEnvelope(config, currentDischarge, 201)
      }
      if (method === 'POST' && url === '/encounters/5001/charges/submit') {
        currentDischarge = sampleDischarge({
          status: 'SETTLEMENT_PENDING',
          settlementNo: 'SET-5001',
          payOrderNo: 'PAY-5001',
          payerUserId: '88001',
          settlementAmount: 120,
          settlementStatus: 'SETTLING',
          version: 1,
        })
        chargeStatus = 'SUBMITTED'
        payStatus = 'PENDING_PAYMENT'
        return okEnvelope(config, {
          encounterId: '5001',
          batchNo: 'SET-5001',
          submittedCount: 1,
          totalAmount: 120,
          status: 'SUBMITTED',
          submittedAt: '2026-12-21T02:00:00Z',
          payOrderNo: 'PAY-5001',
          bizOrderNo: 'SET-5001',
        })
      }
      if (method === 'POST' && url === '/discharges/9001/complete') {
        if (payStatus !== 'PAID') {
          throw errEnvelope(config, 409, InpatientErrorCode.STATE_CONFLICT, '支付单尚未完成付款')
        }
        currentDischarge = {
          ...currentDischarge!,
          status: 'COMPLETED',
          settlementStatus: 'SETTLED',
          completedAt: '2026-12-21T02:10:00Z',
          version: 2,
        }
        chargeStatus = 'SETTLED'
        return okEnvelope(config, currentDischarge)
      }
      if (method === 'POST' && url === '/discharges/9001/cancel') {
        if (failFirstRefund) {
          failFirstRefund = false
          chargeStatus = 'REFUND_PENDING'
          currentDischarge = { ...currentDischarge!, version: 2 }
          throw errEnvelope(config, 424, InpatientErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE, '退款接口超时')
        }
        chargeStatus = 'VOID'
        payStatus = 'REFUNDED'
        currentDischarge = {
          ...currentDischarge!,
          status: 'CANCELLED',
          settlementStatus: 'UNSETTLED',
          cancelReason: '病情变化暂缓出院',
          version: 3,
        }
        return okEnvelope(config, currentDischarge)
      }
      throw new Error(`Unexpected request: ${method} ${url}`)
    }

    const vm = useDischarge()
    await vm.loadEncounters()
    await vm.selectEncounter('5001')

    // 场景 5：发起出院 → 提交结算 → 未付刷新 H-08 仍为 SETTLING → H-03 返回 50005
    await vm.initiate({ plannedDischargeDate: '2026-12-21', reason: '好转出院' })
    expect(vm.discharge.value?.dischargeId).toBe('9001')

    await vm.submitCharges('88001')
    expect(vm.discharge.value?.payOrderNo).toBe('PAY-5001')
    expect(vm.account.value?.payStatus).toBe('PENDING_PAYMENT')
    expect(vm.account.value?.settlementStatus).toBe('SETTLING')

    // 未付款尝试完成出院 -> 50005 且绝不私自改 SETTLED
    const failedComplete = await vm.complete('核对出院')
    expect(failedComplete).toBeNull()
    expect(vm.lastErrorCode.value).toBe(InpatientErrorCode.STATE_CONFLICT)
    expect(vm.discharge.value?.settlementStatus).toBe('SETTLING')

    // 模拟患者在 OP-06 付款后，点击 H-08 只读刷新：payStatus=PAID，但本地 settlementStatus 仍为 SETTLING
    payStatus = 'PAID'
    await vm.refreshAccount()
    expect(vm.account.value?.payStatus).toBe('PAID')
    expect(vm.account.value?.settlementStatus).toBe('SETTLING')

    // 场景 6：已付发起撤销遇 50010 超时 -> 保留 lastErrorCode=50010、展示友好中文提示且费用进入 REFUND_PENDING -> 重试成功置 CANCELLED/VOID
    const failedCancel = await vm.cancel('病情变化暂缓出院')
    expect(failedCancel).toBeNull()
    expect(vm.lastErrorCode.value).toBe(InpatientErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE)
    expect(vm.errorMessage.value).toContain('退款处理中')
    expect(vm.errorMessage.value).not.toMatch(/50010|REFUND_PENDING/)
    expect(vm.charges.value[0]?.status).toBe('REFUND_PENDING')

    const cancelled = await vm.cancel('病情变化暂缓出院')
    expect(cancelled?.status).toBe('CANCELLED')
    expect(cancelled?.settlementStatus).toBe('UNSETTLED')
    expect(vm.charges.value[0]?.status).toBe('VOID')
    expect(seenWriteKeys.length).toBeGreaterThanOrEqual(4)
  })
})
