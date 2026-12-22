import { computed, getCurrentInstance, onUnmounted, ref } from 'vue'
import { ApiError } from '../api/client'
import * as allergyApi from '../api/allergy'
import type {
  AllergyCreateRequest,
  AllergyCreateView,
  AllergyEventView,
  AllergyHistoryQueryParams,
  AllergyProfileView,
  AllergyQueryParams,
  AllergyReviewRequest,
  AllergyReviewView,
  AllergyUpdateRequest,
} from '../api/allergy'
import type { PageResult } from '../api/paging'
import { InpatientErrorCode } from '../types/api'
import {
  asyncScopeAllows,
  createAsyncScope,
  disposeAsyncScope,
  nextAsyncToken,
  toErrorMessage,
} from './clinicalAsync'
import { emptyWriteKey, resetWriteKey, stableWriteKey, type WriteKeyBag } from '../utils/stableWriteKey'

function isAllergyConflict(error: unknown): boolean {
  return error instanceof ApiError
    && (error.code === InpatientErrorCode.VERSION_CONFLICT
      || error.code === InpatientErrorCode.STATE_CONFLICT
      || error.code === 409)
}

export function useAllergy() {
  const profile = ref<AllergyProfileView | null>(null)
  const history = ref<AllergyEventView[]>([])
  const loading = ref(false)
  const historyLoading = ref(false)
  const submitting = ref(false)
  const errorMessage = ref('')
  const isAllergyUnknown = computed(() => profile.value?.allergyStatus === 'UNKNOWN')
  const confirmedItems = computed(() =>
    (profile.value?.items ?? []).filter((item) => item.status === 'CONFIRMED'))
  const pendingItems = computed(() =>
    (profile.value?.items ?? []).filter((item) => item.status === 'PENDING'))

  const scope = createAsyncScope()
  const historyScope = createAsyncScope()
  const refreshScope = createAsyncScope()
  const createBag: WriteKeyBag = emptyWriteKey()
  const reviewBag: WriteKeyBag = emptyWriteKey()
  const updateBag: WriteKeyBag = emptyWriteKey()
  let activePatientId = ''
  let historyPatientId = ''
  let lastProfileParams: AllergyQueryParams | undefined
  let writeSeq = 0

  if (getCurrentInstance()) {
    onUnmounted(() => dispose())
  }

  function dispose() {
    disposeAsyncScope(scope)
    disposeAsyncScope(historyScope)
    disposeAsyncScope(refreshScope)
    loading.value = false
    historyLoading.value = false
    submitting.value = false
    writeSeq += 1
  }

  function resetContext() {
    nextAsyncToken(scope)
    nextAsyncToken(historyScope)
    nextAsyncToken(refreshScope)
    activePatientId = ''
    historyPatientId = ''
    lastProfileParams = undefined
    profile.value = null
    history.value = []
    loading.value = false
    historyLoading.value = false
    submitting.value = false
    errorMessage.value = ''
    resetWriteKey(createBag)
    resetWriteKey(reviewBag)
    resetWriteKey(updateBag)
    writeSeq += 1
  }

  function stillCurrent(patientId: string, contextSeq = scope.seq): boolean {
    return asyncScopeAllows(scope, contextSeq, activePatientId === patientId)
  }

  function queryFromBody(body: {
    purpose?: string | null
    encounterId?: string | null
    registrationId?: string | null
    applicationId?: string | null
  }): AllergyQueryParams {
    const query: AllergyQueryParams = {}
    const purpose = body.purpose?.trim() || lastProfileParams?.purpose
    const encounterId = body.encounterId?.trim() || lastProfileParams?.encounterId
    const registrationId = body.registrationId?.trim() || lastProfileParams?.registrationId
    const applicationId = body.applicationId?.trim() || lastProfileParams?.applicationId
    if (purpose) query.purpose = purpose
    if (encounterId) query.encounterId = encounterId
    if (registrationId) query.registrationId = registrationId
    if (applicationId) query.applicationId = applicationId
    return query
  }

  async function refreshProfileAfterConflict(
    patientId: string,
    params: AllergyQueryParams,
    contextSeq: number,
  ): Promise<void> {
    if (!stillCurrent(patientId, contextSeq)) {
      return
    }
    const token = nextAsyncToken(refreshScope)
    try {
      const latest = await allergyApi.getAllergyProfile(patientId, params)
      if (asyncScopeAllows(refreshScope, token, stillCurrent(patientId, contextSeq))) {
        profile.value = latest
      }
    } catch {
      // 刷新失败时保留原始冲突提示，不能覆盖关键错误信息。
    }
  }

  async function loadProfile(
    patientId: string,
    params?: AllergyQueryParams,
  ): Promise<AllergyProfileView | null> {
    const pid = patientId.trim()
    const previousPatientId = activePatientId
    if (previousPatientId !== pid) {
      const hasStaleHistory = history.value.length > 0
        || (historyPatientId !== '' && historyPatientId !== pid)
      if (previousPatientId || hasStaleHistory) {
        history.value = []
        historyPatientId = ''
        historyLoading.value = false
        nextAsyncToken(historyScope)
      }
    }
    activePatientId = pid
    lastProfileParams = params ? { ...params } : undefined
    const token = nextAsyncToken(scope)
    loading.value = true
    errorMessage.value = ''
    try {
      const view = await allergyApi.getAllergyProfile(pid, params)
      if (!asyncScopeAllows(scope, token, activePatientId === pid)) {
        return null
      }
      profile.value = view
      return view
    } catch (error) {
      if (asyncScopeAllows(scope, token, activePatientId === pid)) {
        profile.value = null
        errorMessage.value = toErrorMessage(error, '过敏档案加载失败')
      }
      throw error
    } finally {
      if (asyncScopeAllows(scope, token, activePatientId === pid)) {
        loading.value = false
      }
    }
  }

  async function loadHistory(
    patientId: string,
    params?: AllergyHistoryQueryParams,
  ): Promise<PageResult<AllergyEventView> | null> {
    const pid = patientId.trim()
    if (activePatientId && activePatientId !== pid) {
      return null
    }
    historyPatientId = pid
    const token = nextAsyncToken(historyScope)
    const inContext = () =>
      asyncScopeAllows(
        historyScope,
        token,
        activePatientId === '' ? historyPatientId === pid : activePatientId === pid,
      )
    historyLoading.value = true
    errorMessage.value = ''
    try {
      const page = await allergyApi.listAllergyHistory(pid, params)
      if (!inContext()) {
        return null
      }
      history.value = Array.isArray(page?.items) ? page.items : []
      return page
    } catch (error) {
      if (!inContext()) {
        return null
      }
      history.value = []
      errorMessage.value = toErrorMessage(error, '过敏史历史加载失败')
      throw error
    } finally {
      if (asyncScopeAllows(historyScope, token, true)) {
        historyLoading.value = false
      }
    }
  }

  async function createAllergy(
    patientId: string,
    body: AllergyCreateRequest,
  ): Promise<AllergyCreateView> {
    const pid = patientId.trim()
    const contextSeq = scope.seq
    activePatientId = pid
    const writeId = ++writeSeq
    const key = stableWriteKey(createBag, { action: 'createAllergy', patientId: pid, body })
    submitting.value = true
    errorMessage.value = ''
    try {
      const created = await allergyApi.createAllergy(pid, body, key)
      resetWriteKey(createBag)
      if (stillCurrent(pid, contextSeq) && profile.value && profile.value.patientId === pid) {
        profile.value = {
          ...profile.value,
          allergyStatus: created.allergyStatus,
          version: created.version,
        }
      }
      return created
    } catch (error) {
      if (stillCurrent(pid, contextSeq)) {
        errorMessage.value = toErrorMessage(error, '过敏记录录入失败')
      }
      throw error
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  async function reviewAllergy(
    patientId: string,
    body: AllergyReviewRequest,
  ): Promise<AllergyReviewView> {
    const pid = patientId.trim()
    const contextSeq = scope.seq
    activePatientId = pid
    const writeId = ++writeSeq
    const key = stableWriteKey(reviewBag, { action: 'reviewAllergy', patientId: pid, body })
    submitting.value = true
    errorMessage.value = ''
    try {
      const reviewed = await allergyApi.reviewAllergy(pid, body, key)
      resetWriteKey(reviewBag)
      if (stillCurrent(pid, contextSeq) && profile.value && profile.value.patientId === pid) {
        profile.value = {
          ...profile.value,
          allergyStatus: reviewed.allergyStatus,
          version: reviewed.version,
          reviewedAt: reviewed.reviewedAt ?? profile.value.reviewedAt,
          items: reviewed.allergyId && reviewed.status
            ? profile.value.items.map((item) =>
              item.allergyId === reviewed.allergyId
                ? { ...item, status: reviewed.status as string, reviewedAt: reviewed.reviewedAt }
                : item)
            : profile.value.items,
        }
      }
      return reviewed
    } catch (error) {
      const message = toErrorMessage(error, '过敏复核失败')
      if (isAllergyConflict(error) && stillCurrent(pid, contextSeq)) {
        errorMessage.value = message
        await refreshProfileAfterConflict(pid, queryFromBody(body), contextSeq)
        if (stillCurrent(pid, contextSeq)) {
          errorMessage.value = message
        }
      } else if (stillCurrent(pid, contextSeq)) {
        errorMessage.value = message
      }
      throw error
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  async function updateAllergy(
    patientId: string,
    allergyId: string,
    body: AllergyUpdateRequest,
  ): Promise<AllergyProfileView> {
    const pid = patientId.trim()
    const aid = allergyId.trim()
    const contextSeq = scope.seq
    activePatientId = pid
    const writeId = ++writeSeq
    const key = stableWriteKey(updateBag, { action: 'updateAllergy', patientId: pid, allergyId: aid, body })
    submitting.value = true
    errorMessage.value = ''
    try {
      const updated = await allergyApi.updateAllergy(pid, aid, body, key)
      resetWriteKey(updateBag)
      if (stillCurrent(pid, contextSeq)) {
        profile.value = updated
      }
      return updated
    } catch (error) {
      const message = toErrorMessage(error, '过敏记录更正失败')
      if (isAllergyConflict(error) && stillCurrent(pid, contextSeq)) {
        errorMessage.value = message
        await refreshProfileAfterConflict(pid, queryFromBody(body), contextSeq)
        if (stillCurrent(pid, contextSeq)) {
          errorMessage.value = message
        }
      } else if (stillCurrent(pid, contextSeq)) {
        errorMessage.value = message
      }
      throw error
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  return {
    profile,
    history,
    loading,
    historyLoading,
    submitting,
    errorMessage,
    isAllergyUnknown,
    confirmedItems,
    pendingItems,
    loadProfile,
    createAllergy,
    reviewAllergy,
    updateAllergy,
    loadHistory,
    resetContext,
    dispose,
  }
}

export type AllergyStation = ReturnType<typeof useAllergy>
