import { getCurrentInstance, onUnmounted, ref } from 'vue'
import { ApiError } from '../api/client'
import * as configApi from '../api/config'
import * as encounterApi from '../api/encounters'
import * as safetyApi from '../api/clinicalSafety'
import type { Ward } from '../api/config'
import type {
  CriticalValueAckRequest,
  CriticalValueAlert,
  CriticalValueQuery,
  HandoverItem,
  HandoverQuery,
  HandoverReport,
} from '../api/clinicalSafety'
import { InpatientErrorCode } from '../types/api'
import {
  asyncScopeAllows,
  createAsyncScope,
  disposeAsyncScope,
  nextAsyncToken,
  toErrorMessage,
} from './clinicalAsync'
import { emptyWriteKey, resetWriteKey, stableWriteKey, type WriteKeyBag } from '../utils/stableWriteKey'

function alertContextOf(wardId: string, filter?: CriticalValueQuery): string {
  return [
    wardId,
    filter?.status ?? '',
    filter?.encounterId ?? '',
    filter?.sourceType ?? '',
  ].join('|')
}

function handoverContextOf(wardId: string, params?: HandoverQuery): string {
  return [wardId, params?.shiftCode ?? '', params?.date ?? ''].join('|')
}

/** 统一识别后端 SBAR 中英文过敏标记，供视图高亮与回归测试复用。 */
export function extractAllergyWarnings(
  item: Pick<HandoverItem, 'highRiskFlags' | 'situation' | 'background'>,
): string[] {
  const warnings: string[] = []
  const add = (warning: string) => {
    if (!warnings.includes(warning)) {
      warnings.push(warning)
    }
  }
  for (const flag of item.highRiskFlags ?? []) {
    if (flag === 'ALLERGY_UNKNOWN' || flag === '过敏史未知' || flag.includes('过敏史未知')) {
      add('过敏史未知')
    }
    if (flag === 'ALLERGY_UNAVAILABLE' || flag === '过敏史未获取' || flag.includes('过敏史未获取')) {
      add('过敏史未获取')
    }
  }
  for (const text of [item.situation ?? '', item.background ?? '']) {
    if (text.includes('过敏史未获取')) {
      add('过敏史未获取')
    }
    if (text.includes('过敏史未知')) {
      add('过敏史未知')
    }
  }
  return warnings
}

export function isAllergyWarningText(text: string | null | undefined): boolean {
  if (!text) {
    return false
  }
  return text.includes('过敏史未知') || text.includes('过敏史未获取')
}

export function useClinicalSafety() {
  const alerts = ref<CriticalValueAlert[]>([])
  const handover = ref<HandoverReport | null>(null)
  const wards = ref<Ward[]>([])
  const wardScopeEncounters = ref<encounterApi.Encounter[]>([])
  const loadingAlerts = ref(false)
  const loadingHandover = ref(false)
  const acking = ref(false)
  const errorMessage = ref('')

  const alertScope = createAsyncScope()
  const ackRefreshScope = createAsyncScope()
  const handoverScope = createAsyncScope()
  const ackBag: WriteKeyBag = emptyWriteKey()
  let alertContext = ''
  let activeAlertWardId = ''
  let handoverContext = ''
  let lastAlertQuery: { wardId: string; filter?: CriticalValueQuery } = { wardId: '' }

  if (getCurrentInstance()) {
    onUnmounted(() => dispose())
  }

  function dispose() {
    disposeAsyncScope(alertScope)
    disposeAsyncScope(ackRefreshScope)
    disposeAsyncScope(handoverScope)
    loadingAlerts.value = false
    loadingHandover.value = false
    acking.value = false
  }

  async function loadWards(): Promise<Ward[]> {
    const rows = await configApi.fetchWards({ status: 'ACTIVE' })
    if (!alertScope.disposed) {
      wards.value = rows
    }
    return rows
  }

  /**
   * 拉本人可读的在院/待出院患者推导责任病区：医生科室未对齐、wardIds 未下发时，
   * 后端危急值/交班按责任关系放行，前端默认病区须与之同口径，不能只按科室过滤。
   */
  async function loadWardScopeEncounters(): Promise<encounterApi.Encounter[]> {
    const [inside, pending] = await Promise.all([
      encounterApi.fetchEncounters({ status: 'IN_HOSPITAL', page: 1, size: encounterApi.PATIENT_LIST_PAGE_SIZE }),
      encounterApi.fetchEncounters({ status: 'PENDING_DISCHARGE', page: 1, size: encounterApi.PATIENT_LIST_PAGE_SIZE }),
    ])
    wardScopeEncounters.value = [...inside.items, ...pending.items]
    return wardScopeEncounters.value
  }

  async function loadAlerts(wardId: string, filter?: CriticalValueQuery): Promise<void> {
    const context = alertContextOf(wardId, filter)
    alertContext = context
    activeAlertWardId = wardId
    lastAlertQuery = { wardId, filter }
    const token = nextAsyncToken(alertScope)
    loadingAlerts.value = true
    errorMessage.value = ''
    try {
      const rows = await safetyApi.listCriticalValues(wardId, filter)
      if (!asyncScopeAllows(alertScope, token, alertContext === context)) {
        return
      }
      alerts.value = rows
    } catch (error) {
      if (!asyncScopeAllows(alertScope, token, alertContext === context)) {
        return
      }
      alerts.value = []
      errorMessage.value = toErrorMessage(error, '危急值队列加载失败')
      throw error
    } finally {
      if (asyncScopeAllows(alertScope, token, alertContext === context)) {
        loadingAlerts.value = false
      }
    }
  }

  async function refreshAlertsAfterConflict(
    wardId: string,
    filter: CriticalValueQuery | undefined,
    requestContext: string,
    requestLoadSeq: number,
  ): Promise<void> {
    if (!isAckContextCurrent(wardId, requestContext)) {
      return
    }
    const token = nextAsyncToken(ackRefreshScope)
    const alive = () => isAckContextCurrent(wardId, requestContext)
      && alertScope.seq === requestLoadSeq
    try {
      const rows = await safetyApi.listCriticalValues(wardId, filter)
      if (!asyncScopeAllows(ackRefreshScope, token, alive())) {
        return
      }
      alerts.value = rows
    } catch {
      // 冲突刷新失败时保留原始冲突提示，避免覆盖关键错误信息。
    } finally {
      if (asyncScopeAllows(ackRefreshScope, token, alive())) {
        loadingAlerts.value = false
      }
    }
  }

  function isAckContextCurrent(wardId: string, requestContext: string): boolean {
    return !alertScope.disposed
      && activeAlertWardId === wardId
      && alertContext === requestContext
  }

  async function ackAlert(
    wardId: string,
    alertId: string,
    payload: CriticalValueAckRequest,
  ): Promise<CriticalValueAlert> {
    const requestContext = alertContext
    const requestLoadSeq = alertScope.seq
    const requestFilter = lastAlertQuery.wardId === wardId ? lastAlertQuery.filter : undefined
    const key = stableWriteKey(ackBag, {
      wardId,
      alertId,
      actionNote: payload.actionNote,
      version: payload.version,
    })
    acking.value = true
    errorMessage.value = ''
    try {
      const acked = await safetyApi.ackCriticalValue(alertId, payload, key)
      resetWriteKey(ackBag)
      if (isAckContextCurrent(wardId, requestContext)) {
        const index = alerts.value.findIndex((item) => item.alertId === acked.alertId)
        if (index >= 0) {
          alerts.value.splice(index, 1, acked)
        }
      }
      return acked
    } catch (error) {
      let message = toErrorMessage(error, '危急值签收失败')
      const code = error instanceof ApiError ? error.code : null
      const conflict = code === InpatientErrorCode.VERSION_CONFLICT
        || code === InpatientErrorCode.STATE_CONFLICT
      if (conflict) {
        if (!message.includes('刷新')) {
          message = `${message}，已刷新最新危急值队列，请核对后重试`
        }
        if (isAckContextCurrent(wardId, requestContext)) {
          errorMessage.value = message
          if (alertScope.seq === requestLoadSeq) {
            await refreshAlertsAfterConflict(wardId, requestFilter, requestContext, requestLoadSeq)
            if (isAckContextCurrent(wardId, requestContext)) {
              // 刷新成功不得覆盖冲突提示。
              errorMessage.value = message
            }
          }
        }
      } else if (isAckContextCurrent(wardId, requestContext)) {
        errorMessage.value = message
      }
      throw error
    } finally {
      acking.value = false
    }
  }

  async function loadHandover(wardId: string, params?: HandoverQuery): Promise<void> {
    const context = handoverContextOf(wardId, params)
    handoverContext = context
    const token = nextAsyncToken(handoverScope)
    loadingHandover.value = true
    errorMessage.value = ''
    try {
      const report = await safetyApi.getHandoverReport(wardId, params)
      if (!asyncScopeAllows(handoverScope, token, handoverContext === context)) {
        return
      }
      handover.value = report
    } catch (error) {
      if (!asyncScopeAllows(handoverScope, token, handoverContext === context)) {
        return
      }
      handover.value = null
      errorMessage.value = toErrorMessage(error, 'SBAR 交接班加载失败')
      throw error
    } finally {
      if (asyncScopeAllows(handoverScope, token, handoverContext === context)) {
        loadingHandover.value = false
      }
    }
  }

  return {
    alerts,
    handover,
    wards,
    wardScopeEncounters,
    loadingAlerts,
    loadingHandover,
    acking,
    errorMessage,
    loadWards,
    loadWardScopeEncounters,
    loadAlerts,
    ackAlert,
    loadHandover,
    dispose,
  }
}
