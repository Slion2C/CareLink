import { computed, getCurrentInstance, onUnmounted, ref } from 'vue'
import * as dischargeApi from '../api/discharge'
import type {
  AccountSummary,
  AdjustChargeRequest,
  CancelDischargeRequest,
  ChargeGenerateResult,
  ChargeItem,
  ChargeSubmitResult,
  CompleteDischargeRequest,
  DischargeProcess,
  GenerateChargeRequest,
  InitiateDischargeRequest,
  NumericInput,
  SubmitChargeRequest,
  VoidChargeRequest,
} from '../api/discharge'
import * as encounterApi from '../api/encounters'
import type { Encounter } from '../api/encounters'
import * as emrApi from '../api/emr'
import * as orderApi from '../api/orders'
import { ApiError } from '../api/client'
import { InpatientErrorCode } from '../types/api'
import { useAuthStore } from '../stores/auth'
import {
  asyncScopeAllows,
  createAsyncScope,
  disposeAsyncScope,
  nextAsyncToken,
} from './clinicalAsync'
import { rolePermissions, type RolePermissionFlags } from './useRolePermissions'
import { emptyWriteKey, resetWriteKey, stableWriteKey, type WriteKeyBag } from '../utils/stableWriteKey'
import { humanizeErrorMessage, toUserErrorMessage } from '../utils/userErrorMessage'

export type {
  AccountChargeCategory,
  AccountDailyCharge,
  AccountSummary,
  ChargeSplitStatus,
  InsuranceType,
  AdjustChargeRequest,
  CancelDischargeRequest,
  ChargeGenerateResult,
  ChargeItem,
  ChargeSubmitResult,
  CompleteDischargeRequest,
  DischargeProcess,
  GenerateChargeRequest,
  InitiateDischargeRequest,
  SubmitChargeRequest,
  VoidChargeRequest,
} from '../api/discharge'
export type { Encounter } from '../api/encounters'

export const PAYER_ID_PATTERN = /^[1-9][0-9]{0,18}$/

export const CHARGE_PAGE_SIZE = 200
/** 费用分页拉全的页数上限（200×100=20000 条），防异常 total 无限拉取。 */
export const CHARGE_MAX_PAGES = 100

/**
 * 费用分页拉全：后端按计费日期降序，第一页即最新费用；汇总（未出账金额等）
 * 基于全量列表计算，不能只取第一页 200 条把最新/其余费用截掉。
 */
export async function fetchAllCharges(
  encounterId: string,
  fetchPage: (page: number, size: number) => Promise<{ items?: ChargeItem[] | null, total?: number | null }>
    = (page, size) => dischargeApi.fetchCharges(encounterId, { page, size }),
): Promise<ChargeItem[]> {
  const all: ChargeItem[] = []
  for (let page = 1; page <= CHARGE_MAX_PAGES; page++) {
    const result = await fetchPage(page, CHARGE_PAGE_SIZE)
    const items = result?.items ?? []
    all.push(...items)
    const total = result?.total ?? all.length
    if (items.length === 0 || all.length >= total) {
      break
    }
  }
  return all
}

export function validatePayerUserId(raw: string, actorUserId?: string | null): string | null {
  const value = (raw ?? '').trim()
  if (!PAYER_ID_PATTERN.test(value)) {
    return '付款人账号必须为 1～19 位正整数，不能为空、前导零、字母或符号'
  }
  const actor = (actorUserId ?? '').trim()
  if (actor.length > 0 && /^[0-9]+$/.test(actor)) {
    const normalize = (input: string) => input.replace(/^0+(?=\d)/, '')
    if (normalize(value) === normalize(actor)) {
      return '付款人账号不能与当前登录医护账号相同'
    }
  }
  return null
}

export interface DischargeActionVisibility {
  canInitiate: boolean
  canGenerateCharges: boolean
  canSubmitCharges: boolean
  canComplete: boolean
  canCancel: boolean
  canMutateCharge: (item: Pick<ChargeItem, 'status'>) => boolean
}

export function dischargeActionVisibility(
  flags: RolePermissionFlags,
  encounter: Encounter | null | undefined,
  discharge: DischargeProcess | null | undefined,
  account: AccountSummary | null | undefined,
  charges: readonly ChargeItem[],
): DischargeActionVisibility {
  // 待出院仍在院办理结算/完成/取消；发起出院只限在院且无进行中流程（已取消可重新发起）。
  const inHospital = encounter?.status === 'IN_HOSPITAL' || encounter?.status === 'PENDING_DISCHARGE'
  const hasRefundPending = charges.some((item) => item.status === 'REFUND_PENDING')
  const isZeroSettled = discharge?.settlementStatus === 'SETTLED'
    && (discharge?.settlementAmount ?? 0) === 0
    && !discharge?.payOrderNo
  const settlementInFlight = Boolean(discharge?.settlementNo)
    && discharge?.settlementStatus === 'SETTLING'
    && !discharge?.payOrderNo
  const pendingPayment = Boolean(discharge?.payOrderNo)
    && account?.payStatus === 'PENDING_PAYMENT'
  const activeProcess = Boolean(discharge)
    && discharge?.status !== 'COMPLETED'
    && discharge?.status !== 'CANCELLED'

  return {
    canInitiate: flags.canInitiateDischarge && encounter?.status === 'IN_HOSPITAL' && (discharge == null || discharge.status === 'CANCELLED'),
    canGenerateCharges: flags.canManageCharges && inHospital && discharge?.status !== 'COMPLETED',
    canSubmitCharges: flags.canManageCharges
      && inHospital
      && discharge != null
      && discharge.status !== 'COMPLETED'
      && discharge.status !== 'CANCELLED'
      && discharge.settlementStatus === 'UNSETTLED'
      && !discharge.settlementNo,
    canComplete: flags.canCompleteDischarge
      && inHospital
      && activeProcess
      && !hasRefundPending
      && (isZeroSettled || (Boolean(discharge?.payOrderNo) && account?.payStatus === 'PAID')),
    canCancel: flags.canCancelDischarge
      && inHospital
      && activeProcess
      && !settlementInFlight
      && !pendingPayment,
    canMutateCharge: (item: Pick<ChargeItem, 'status'>) => flags.canManageCharges
      && item.status === 'UNBILLED'
      && inHospital,
  }
}

export function formatDischargeError(error: unknown): string {
  if (error instanceof ApiError) {
    const detail = (error.message || '').trim()
    if (error.code === InpatientErrorCode.STATE_CONFLICT) {
      const text = detail || '当前状态不支持此操作，请刷新页面核对最新状态'
      return humanizeErrorMessage(text, error.code, '当前状态不支持此操作，请刷新页面核对最新状态')
    }
    if (error.code === InpatientErrorCode.VERSION_CONFLICT) {
      const text = detail || '数据版本已更新，请刷新后重试'
      return humanizeErrorMessage(text, error.code, text)
    }
    if (error.code === InpatientErrorCode.IDEMPOTENCY_CONFLICT) {
      const text = detail || '检测到重复提交或付款人发生变化，请核对后重试'
      return humanizeErrorMessage(text, error.code, text)
    }
    if (error.code === InpatientErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE) {
      const base = humanizeErrorMessage(detail || '外部缴费服务暂不可用', error.code, '外部缴费服务暂不可用')
      if (base.includes('退款处理中')) {
        return base
      }
      return `${base}（若为退费超时，费用已保留在「退款处理中」状态并阻断出院，请核对原单后重试）`
    }
    if (error.code === InpatientErrorCode.INVALID_PARAMETER) {
      const text = detail || '输入信息不完整或格式有误，请检查后重试'
      return humanizeErrorMessage(text, error.code, text)
    }
    return toUserErrorMessage(error, '请求失败')
  }
  return toUserErrorMessage(error, '请求失败')
}

const DECIMAL_PATTERN = /^\d+(\.\d+)?$/
const MAX_QUANTITY_SCALED = 999_999_999_999n
const MAX_MONEY_SCALED = 999_999_999_999n

function scaledInteger(input: NumericInput | null | undefined, maxDecimals: number): bigint | null {
  if (input == null) {
    return null
  }
  const text = typeof input === 'number' ? String(input) : input.trim()
  if (!DECIMAL_PATTERN.test(text)) {
    return null
  }
  const [integerPart, fractionPart = ''] = text.split('.')
  if (fractionPart.length > maxDecimals) {
    return null
  }
  const padded = fractionPart.padEnd(maxDecimals, '0')
  return BigInt(integerPart + padded)
}

export function validateAdjustChargeInput(
  input: Pick<AdjustChargeRequest, 'quantity' | 'unitPrice' | 'amount'>,
): string | null {
  const quantity = scaledInteger(input.quantity, 3)
  const unitPrice = scaledInteger(input.unitPrice, 2)
  const amount = scaledInteger(input.amount, 2)
  if (quantity == null || quantity <= 0n || quantity > MAX_QUANTITY_SCALED) {
    return '数量必须大于 0 且最多 3 位小数，整数部分不超过 9 位'
  }
  if (unitPrice == null || unitPrice > MAX_MONEY_SCALED) {
    return '单价必须为非负金额且最多 2 位小数'
  }
  if (amount == null || amount > MAX_MONEY_SCALED) {
    return '金额必须为非负金额且最多 2 位小数'
  }
  const numerator = unitPrice * quantity
  const expected = (numerator + 500n) / 1000n
  if (expected !== amount) {
    return '金额必须等于数量 × 单价（四舍五入保留两位小数）'
  }
  return null
}

interface SnapshotOutcome {
  alive: boolean
  error: unknown
}

export function useDischarge() {
  const auth = useAuthStore()
  const flags = computed(() => rolePermissions(auth.roles))
  const scope = createAsyncScope()
  const encounters = ref<Encounter[]>([])
  const selectedEncounterId = ref('')
  const discharge = ref<DischargeProcess | null>(null)
  const charges = ref<ChargeItem[]>([])
  const account = ref<AccountSummary | null>(null)
  const summarySigned = ref(false)
  const summaryStatus = ref<string | null>(null)
  const openOrderCount = ref(0)
  const loading = ref(false)
  const saving = ref(false)
  const errorMessage = ref('')
  const lastErrorCode = ref<number | null>(null)
  let activeWrites = 0

  const initiateBag: WriteKeyBag = emptyWriteKey()
  const completeBag: WriteKeyBag = emptyWriteKey()
  const cancelBag: WriteKeyBag = emptyWriteKey()
  const generateBag: WriteKeyBag = emptyWriteKey()
  const submitBag: WriteKeyBag = emptyWriteKey()
  const voidBag: WriteKeyBag = emptyWriteKey()
  const adjustBag: WriteKeyBag = emptyWriteKey()

  const selectedEncounter = computed(
    () => encounters.value.find((item) => item.encounterId === selectedEncounterId.value) ?? null,
  )
  const visibility = computed(() => dischargeActionVisibility(
    flags.value,
    selectedEncounter.value,
    discharge.value,
    account.value,
    charges.value,
  ))

  if (getCurrentInstance()) {
    onUnmounted(() => disposeAsyncScope(scope))
  }

  function remember(error: unknown) {
    lastErrorCode.value = error instanceof ApiError ? error.code : null
    errorMessage.value = formatDischargeError(error)
  }

  function clearError() {
    errorMessage.value = ''
    lastErrorCode.value = null
  }

  function localError(code: number, detail: string) {
    lastErrorCode.value = code
    errorMessage.value = humanizeErrorMessage(detail, code, '输入信息不完整或格式有误，请检查后重试')
  }

  async function loadEncounters() {
    loading.value = true
    clearError()
    try {
      // 在院患者办理出院结算；已出院患者保留入口，只读查看结算明细。
      const [inHospital, pendingDischarge, discharged] = await Promise.all([
        encounterApi.fetchEncounters({ status: 'IN_HOSPITAL', page: 1, size: 50 }),
        encounterApi.fetchEncounters({ status: 'PENDING_DISCHARGE', page: 1, size: 50 }),
        encounterApi.fetchEncounters({ status: 'DISCHARGED', page: 1, size: 50 }),
      ])
      const seen = new Set<string>()
      encounters.value = [...(inHospital.items ?? []), ...(pendingDischarge.items ?? []), ...(discharged.items ?? [])]
        .filter((item) => {
          if (seen.has(item.encounterId)) {
            return false
          }
          seen.add(item.encounterId)
          return true
        })
    } catch (error) {
      encounters.value = []
      remember(error)
      throw error
    } finally {
      loading.value = false
    }
  }

  async function loadSnapshot(encounterId: string, token: number): Promise<SnapshotOutcome> {
    const alive = () => asyncScopeAllows(scope, token, selectedEncounterId.value === encounterId)
    const results = await Promise.allSettled([
      dischargeApi.fetchEncounterDischarge(encounterId),
      fetchAllCharges(encounterId),
      dischargeApi.fetchAccount(encounterId),
      emrApi.fetchInpatientRecords(encounterId, 1, 100),
      // 未关闭医嘱数取后端按状态过滤的分页 total 全量计数（与服务端出院门禁
      // PENDING_VERIFY + ACTIVE 口径一致），不能只数列表前 50 条，否则超量时低估。
      Promise.all([
        orderApi.fetchOrders(encounterId, { status: 'PENDING_VERIFY', page: 1, size: 1 }),
        orderApi.fetchOrders(encounterId, { status: 'ACTIVE', page: 1, size: 1 }),
      ]),
    ])
    if (!alive()) {
      return { alive: false, error: null }
    }
    let firstError: unknown = null
    const [dischargeResult, chargesResult, accountResult, emrResult, ordersResult] = results
    if (dischargeResult.status === 'fulfilled') {
      discharge.value = dischargeResult.value ?? null
    } else {
      firstError = dischargeResult.reason
    }
    if (chargesResult.status === 'fulfilled') {
      charges.value = chargesResult.value ?? []
    } else {
      firstError = firstError ?? chargesResult.reason
    }
    if (accountResult.status === 'fulfilled') {
      account.value = accountResult.value ?? null
    } else {
      firstError = firstError ?? accountResult.reason
    }
    if (emrResult.status === 'fulfilled') {
      const records = (emrResult.value?.items ?? []) as Array<{ recordType?: string | null; status?: string | null }>
      const summaries = records.filter((item) => item.recordType === 'DISCHARGE')
      const signed = summaries.find((item) => item.status === 'SIGNED' || item.status === 'ARCHIVED')
      summarySigned.value = Boolean(signed)
      // 区分「小结未签字」与「尚未创建小结」，门禁提示不能混报。
      summaryStatus.value = signed?.status ?? summaries[0]?.status ?? null
    } else {
      firstError = firstError ?? emrResult.reason
    }
    if (ordersResult.status === 'fulfilled') {
      openOrderCount.value = (ordersResult.value ?? []).reduce(
        (sum, page) => sum + (page?.total ?? 0),
        0,
      )
    } else {
      firstError = firstError ?? ordersResult.reason
    }
    return { alive: true, error: firstError }
  }

  async function selectEncounter(encounterId: string) {
    const id = encounterId.trim()
    selectedEncounterId.value = id
    discharge.value = null
    charges.value = []
    account.value = null
    summarySigned.value = false
    summaryStatus.value = null
    openOrderCount.value = 0
    clearError()
    if (!id) {
      return
    }
    const token = nextAsyncToken(scope)
    loading.value = true
    try {
      const outcome = await loadSnapshot(id, token)
      if (outcome.alive && outcome.error) {
        remember(outcome.error)
      }
    } finally {
      if (asyncScopeAllows(scope, token, selectedEncounterId.value === id)) {
        loading.value = false
      }
    }
  }

  async function refreshAccount(): Promise<AccountSummary | null> {
    const encounterId = selectedEncounterId.value
    if (!encounterId) {
      return null
    }
    const token = scope.seq
    const alive = () => asyncScopeAllows(scope, token, selectedEncounterId.value === encounterId)
    try {
      const summary = await dischargeApi.fetchAccount(encounterId)
      if (!alive()) {
        return null
      }
      account.value = summary
      return summary
    } catch (error) {
      if (alive()) {
        remember(error)
      }
      return null
    }
  }

  async function refreshCurrent(): Promise<void> {
    const encounterId = selectedEncounterId.value
    if (!encounterId) {
      return
    }
    const token = scope.seq
    const outcome = await loadSnapshot(encounterId, token)
    if (outcome.alive && outcome.error) {
      remember(outcome.error)
    }
  }

  interface WriteOptions<T> {
    onSuccess?: (result: T) => Promise<void> | void
    onFailure?: (error: unknown) => Promise<void> | void
    refresh?: boolean
  }

  async function runWrite<T>(
    bag: WriteKeyBag,
    payload: unknown,
    action: (key: string) => Promise<T>,
    options: WriteOptions<T> = {},
  ): Promise<T | null> {
    const token = scope.seq
    const encounterId = selectedEncounterId.value
    const dischargeId = discharge.value?.dischargeId ?? null
    const alive = () => asyncScopeAllows(
      scope,
      token,
      selectedEncounterId.value === encounterId
        && (dischargeId == null || discharge.value?.dischargeId === dischargeId),
    )
    const key = stableWriteKey(bag, payload)
    activeWrites += 1
    saving.value = true
    clearError()
    try {
      const result = await action(key)
      resetWriteKey(bag)
      if (alive()) {
        if (options.onSuccess) {
          await options.onSuccess(result)
        }
        if (options.refresh !== false) {
          const outcome = await loadSnapshot(encounterId, token)
          if (outcome.alive && outcome.error) {
            remember(outcome.error)
          }
        }
      }
      return alive() ? result : null
    } catch (error) {
      if (alive()) {
        if (options.onFailure) {
          await options.onFailure(error)
        }
        if (alive()) {
          remember(error)
        }
      }
      return null
    } finally {
      activeWrites -= 1
      saving.value = activeWrites > 0
    }
  }

  async function initiate(body: InitiateDischargeRequest): Promise<DischargeProcess | null> {
    const encounterId = selectedEncounterId.value
    if (!encounterId) {
      localError(InpatientErrorCode.INVALID_PARAMETER, '请先选择在院患者')
      return null
    }
    const normalized: InitiateDischargeRequest = {
      plannedDischargeDate: body?.plannedDischargeDate ? body.plannedDischargeDate.trim() : null,
      reason: body?.reason ? body.reason.trim() : null,
      dischargeType: body?.dischargeType ?? 'IMPROVED',
      followUpOwner: body?.followUpOwner ? body.followUpOwner.trim() : null,
      followUpPhone: body?.followUpPhone ? body.followUpPhone.trim() : null,
      consentDocRef: body?.consentDocRef ? body.consentDocRef.trim() : null,
    }
    return runWrite(
      initiateBag,
      { encounterId, body: normalized },
      (key) => dischargeApi.initiateDischarge(encounterId, normalized, key),
      {
        onSuccess: (result) => {
          discharge.value = result
          encounters.value = encounters.value.map((item) => (
            item.encounterId === result.encounterId
              ? { ...item, status: 'PENDING_DISCHARGE' }
              : item
          ))
        },
      },
    )
  }

  async function submitCharges(
    payerUserId: string,
    chargeIds?: string[],
  ): Promise<ChargeSubmitResult | null> {
    const encounterId = selectedEncounterId.value
    if (!encounterId) {
      localError(InpatientErrorCode.INVALID_PARAMETER, '请先选择在院患者')
      return null
    }
    const payerError = validatePayerUserId(payerUserId, auth.userId)
    if (payerError) {
      localError(InpatientErrorCode.INVALID_PARAMETER, payerError)
      return null
    }
    const canonicalPayer = payerUserId.trim()
    const body: SubmitChargeRequest = chargeIds && chargeIds.length > 0
      ? { payerUserId: canonicalPayer, chargeIds }
      : { payerUserId: canonicalPayer }
    return runWrite(
      submitBag,
      { encounterId, payerUserId: canonicalPayer, chargeIds: chargeIds ?? null },
      (key) => dischargeApi.submitCharges(encounterId, body, key),
    )
  }

  async function complete(note?: string | null): Promise<DischargeProcess | null> {
    const current = discharge.value
    if (!current) {
      localError(InpatientErrorCode.STATE_CONFLICT, '尚未发起出院流程')
      return null
    }
    const body: CompleteDischargeRequest = {
      settlementNo: current.settlementNo ?? null,
      note: note ? note.trim() : null,
    }
    return runWrite(
      completeBag,
      { dischargeId: current.dischargeId, encounterId: current.encounterId, body },
      (key) => dischargeApi.completeDischarge(current.dischargeId, body, key),
      {
        onSuccess: (result) => {
          discharge.value = result
          // 完成出院后患者卡片转已出院，留在列表中只读查看结算明细。
          encounters.value = encounters.value.map((item) => (
            item.encounterId === result.encounterId
              ? { ...item, status: 'DISCHARGED', bedId: null }
              : item
          ))
        },
      },
    )
  }

  async function cancel(reason: string): Promise<DischargeProcess | null> {
    const current = discharge.value
    if (!current) {
      localError(InpatientErrorCode.STATE_CONFLICT, '尚未发起出院流程')
      return null
    }
    const trimmed = (reason ?? '').trim()
    if (!trimmed) {
      localError(InpatientErrorCode.INVALID_PARAMETER, '请填写撤销出院原因')
      return null
    }
    if (trimmed.length > 500) {
      localError(InpatientErrorCode.INVALID_PARAMETER, '撤销原因不能超过 500 字')
      return null
    }
    if (typeof current.version !== 'number') {
      localError(InpatientErrorCode.VERSION_CONFLICT, '出院流程版本缺失，请刷新后重试')
      return null
    }
    const body: CancelDischargeRequest = { reason: trimmed, version: current.version }
    return runWrite(
      cancelBag,
      { dischargeId: current.dischargeId, encounterId: current.encounterId, reason: trimmed, version: current.version },
      (key) => dischargeApi.cancelDischarge(current.dischargeId, body, key),
      {
        onSuccess: (result) => {
          discharge.value = result
          encounters.value = encounters.value.map((item) => (
            item.encounterId === result.encounterId
              ? { ...item, status: 'IN_HOSPITAL' }
              : item
          ))
        },
        onFailure: async (error) => {
          if (error instanceof ApiError
            && error.code === InpatientErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE) {
            const token = scope.seq
            await loadSnapshot(current.encounterId, token)
          }
        },
      },
    )
  }

  async function generateCharges(body: GenerateChargeRequest): Promise<ChargeGenerateResult | null> {
    const encounterId = selectedEncounterId.value
    if (!encounterId) {
      localError(InpatientErrorCode.INVALID_PARAMETER, '请先选择在院患者')
      return null
    }
    const fromDate = (body?.fromDate ?? '').trim()
    const toDate = (body?.toDate ?? '').trim()
    if (!fromDate || !toDate) {
      localError(InpatientErrorCode.INVALID_PARAMETER, '请填写计费开始与结束日期')
      return null
    }
    const normalized: GenerateChargeRequest = {
      fromDate,
      toDate,
      forceRecalculate: Boolean(body?.forceRecalculate),
    }
    return runWrite(
      generateBag,
      { encounterId, ...normalized },
      (key) => dischargeApi.generateCharges(encounterId, normalized, key),
    )
  }

  async function voidCharge(chargeId: string, reason: string, version: number): Promise<ChargeItem | null> {
    const encounterId = selectedEncounterId.value
    if (!encounterId) {
      localError(InpatientErrorCode.INVALID_PARAMETER, '请先选择在院患者')
      return null
    }
    const trimmed = (reason ?? '').trim()
    if (!trimmed) {
      localError(InpatientErrorCode.INVALID_PARAMETER, '请填写作废原因')
      return null
    }
    if (trimmed.length > 500) {
      localError(InpatientErrorCode.INVALID_PARAMETER, '作废原因不能超过 500 字')
      return null
    }
    if (typeof version !== 'number' || !Number.isInteger(version)) {
      localError(InpatientErrorCode.INVALID_PARAMETER, '费用版本缺失，请刷新后重试')
      return null
    }
    const body: VoidChargeRequest = { reason: trimmed, version }
    return runWrite(
      voidBag,
      { encounterId, chargeId, reason: trimmed, version },
      (key) => dischargeApi.voidCharge(chargeId, body, key),
    )
  }

  async function adjustCharge(
    chargeId: string,
    input: AdjustChargeRequest,
  ): Promise<ChargeItem | null> {
    const encounterId = selectedEncounterId.value
    if (!encounterId) {
      localError(InpatientErrorCode.INVALID_PARAMETER, '请先选择在院患者')
      return null
    }
    const invalid = validateAdjustChargeInput(input)
    if (invalid) {
      localError(InpatientErrorCode.INVALID_PARAMETER, invalid)
      return null
    }
    const trimmed = (input.reason ?? '').trim()
    if (!trimmed) {
      localError(InpatientErrorCode.INVALID_PARAMETER, '请填写调整原因')
      return null
    }
    if (trimmed.length > 500) {
      localError(InpatientErrorCode.INVALID_PARAMETER, '调整原因不能超过 500 字')
      return null
    }
    if (typeof input.version !== 'number' || !Number.isInteger(input.version)) {
      localError(InpatientErrorCode.INVALID_PARAMETER, '费用版本缺失，请刷新后重试')
      return null
    }
    const body: AdjustChargeRequest = {
      quantity: input.quantity,
      unitPrice: input.unitPrice,
      amount: input.amount,
      reason: trimmed,
      version: input.version,
    }
    return runWrite(
      adjustBag,
      {
        encounterId,
        chargeId,
        quantity: body.quantity,
        unitPrice: body.unitPrice,
        amount: body.amount,
        reason: trimmed,
        version: input.version,
      },
      (key) => dischargeApi.adjustCharge(chargeId, body, key),
    )
  }

  return {
    encounters,
    selectedEncounterId,
    selectedEncounter,
    discharge,
    charges,
    account,
    summarySigned,
    summaryStatus,
    openOrderCount,
    loading,
    saving,
    errorMessage,
    lastErrorCode,
    visibility,
    loadEncounters,
    selectEncounter,
    refreshAccount,
    refreshCurrent,
    initiate,
    submitCharges,
    complete,
    cancel,
    generateCharges,
    voidCharge,
    adjustCharge,
  }
}
