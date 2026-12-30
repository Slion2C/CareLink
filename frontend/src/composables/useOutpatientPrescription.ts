import { getCurrentInstance, onUnmounted, ref } from 'vue'
import { ApiError } from '../api/client'
import * as prescriptionApi from '../api/outpatientPrescription'
import type {
  ArchivePrescriptionEmrView,
  CancelPrescriptionRequest,
  CreatePrescriptionRequest,
  InteractionWarning,
  PharmacyCheckInView,
  PrescriptionView,
} from '../api/outpatientPrescription'
import { InpatientErrorCode } from '../types/api'
import {
  asyncScopeAllows,
  createAsyncScope,
  disposeAsyncScope,
  nextAsyncToken,
  toErrorMessage,
} from './clinicalAsync'
import { emptyWriteKey, resetWriteKey, stableWriteKey, type WriteKeyBag } from '../utils/stableWriteKey'

function isPrescriptionConflict(error: unknown): boolean {
  return error instanceof ApiError
    && (error.code === InpatientErrorCode.STATE_CONFLICT
      || error.code === InpatientErrorCode.VERSION_CONFLICT
      || error.code === 409)
}

export function canOperatePrescriptionStatus(status: string | null | undefined): boolean {
  return status === 'CONFIRMED'
}

export function useOutpatientPrescription() {
  const prescriptions = ref<PrescriptionView[]>([])
  const currentPrescription = ref<PrescriptionView | null>(null)
  const lastArchive = ref<ArchivePrescriptionEmrView | null>(null)
  const lastCheckIn = ref<PharmacyCheckInView | null>(null)
  const lastInteractionUnchecked = ref(false)
  const lastInteractionWarnings = ref<InteractionWarning[]>([])
  const lastAssistantMessage = ref('')
  const adviceLoading = ref(false)
  const loading = ref(false)
  const submitting = ref(false)
  const errorMessage = ref('')

  const scope = createAsyncScope()
  const refreshScope = createAsyncScope()
  const createBag: WriteKeyBag = emptyWriteKey()
  const cancelBag: WriteKeyBag = emptyWriteKey()
  const archiveBag: WriteKeyBag = emptyWriteKey()
  const checkInBag: WriteKeyBag = emptyWriteKey()
  let activeRegistrationId = ''
  let activePrescriptionId = ''
  let writeSeq = 0

  if (getCurrentInstance()) {
    onUnmounted(() => dispose())
  }

  function dispose() {
    disposeAsyncScope(scope)
    disposeAsyncScope(refreshScope)
    loading.value = false
    submitting.value = false
    writeSeq += 1
  }

  function resetContext() {
    nextAsyncToken(scope)
    nextAsyncToken(refreshScope)
    activeRegistrationId = ''
    activePrescriptionId = ''
    prescriptions.value = []
    currentPrescription.value = null
    lastArchive.value = null
    lastCheckIn.value = null
    lastInteractionUnchecked.value = false
    lastInteractionWarnings.value = []
    lastAssistantMessage.value = ''
    loading.value = false
    submitting.value = false
    errorMessage.value = ''
    resetWriteKey(createBag)
    resetWriteKey(cancelBag)
    resetWriteKey(archiveBag)
    resetWriteKey(checkInBag)
    writeSeq += 1
  }

  function rememberPrescription(view: PrescriptionView) {
    const index = prescriptions.value.findIndex((item) => item.prescriptionId === view.prescriptionId)
    if (index >= 0) {
      prescriptions.value = prescriptions.value.map((item, idx) => idx === index ? view : item)
    } else if (activeRegistrationId && view.registrationId === activeRegistrationId) {
      prescriptions.value = [view, ...prescriptions.value]
    }
  }

  function stillRegistration(registrationId: string, requestSeq: number): boolean {
    return asyncScopeAllows(scope, requestSeq, activeRegistrationId === registrationId)
  }

  function stillPrescription(
    registrationId: string,
    prescriptionId: string,
    requestSeq: number,
  ): boolean {
    return asyncScopeAllows(
      scope,
      requestSeq,
      activeRegistrationId === registrationId && activePrescriptionId === prescriptionId,
    )
  }

  async function refreshAfterConflict(
    registrationId: string,
    prescriptionId: string,
    requestSeq: number,
  ): Promise<void> {
    if (!stillPrescription(registrationId, prescriptionId, requestSeq)
      && !stillRegistration(registrationId, requestSeq)) {
      return
    }
    const token = nextAsyncToken(refreshScope)
    const listPromise = registrationId
      ? prescriptionApi.listPrescriptionsByRegistration(registrationId).catch(() => null)
      : Promise.resolve(null)
    const detailPromise = prescriptionId
      ? prescriptionApi.getPrescription(prescriptionId).catch(() => null)
      : Promise.resolve(null)
    const [list, detail] = await Promise.all([listPromise, detailPromise])
    const sameRegistration = stillRegistration(registrationId, requestSeq)
    if (!sameRegistration || !asyncScopeAllows(refreshScope, token, true)) {
      return
    }
    if (list) {
      prescriptions.value = list
    }
    if (detail && (!activePrescriptionId || activePrescriptionId === prescriptionId)) {
      currentPrescription.value = detail
      rememberPrescription(detail)
    }
  }

  async function loadByRegistration(registrationId: string): Promise<PrescriptionView[] | null> {
    const regId = registrationId.trim()
    if (activeRegistrationId && activeRegistrationId !== regId) {
      resetContext()
    }
    activeRegistrationId = regId
    const token = nextAsyncToken(scope)
    loading.value = true
    errorMessage.value = ''
    try {
      const rows = await prescriptionApi.listPrescriptionsByRegistration(regId)
      if (!asyncScopeAllows(scope, token, activeRegistrationId === regId)) {
        return null
      }
      prescriptions.value = Array.isArray(rows) ? rows : []
      return prescriptions.value
    } catch (error) {
      if (asyncScopeAllows(scope, token, activeRegistrationId === regId)) {
        prescriptions.value = []
        errorMessage.value = toErrorMessage(error, '处方列表加载失败')
      }
      throw error
    } finally {
      if (asyncScopeAllows(scope, token, activeRegistrationId === regId)) {
        loading.value = false
      }
    }
  }

  async function loadDetail(prescriptionId: string): Promise<PrescriptionView | null> {
    const id = prescriptionId.trim()
    if (activePrescriptionId !== id) {
      lastArchive.value = null
      lastCheckIn.value = null
      lastInteractionUnchecked.value = false
      lastInteractionWarnings.value = []
      lastAssistantMessage.value = ''
    lastAssistantMessage.value = ''
    }
    activePrescriptionId = id
    const known = prescriptions.value.find((item) => item.prescriptionId === id)
    if (known?.registrationId) {
      activeRegistrationId = known.registrationId
    }
    const token = nextAsyncToken(scope)
    loading.value = true
    errorMessage.value = ''
    try {
      const view = await prescriptionApi.getPrescription(id)
      if (!asyncScopeAllows(scope, token, activePrescriptionId === id)) {
        return null
      }
      currentPrescription.value = view
      rememberPrescription(view)
      return view
    } catch (error) {
      if (asyncScopeAllows(scope, token, activePrescriptionId === id)) {
        currentPrescription.value = null
        errorMessage.value = toErrorMessage(error, '处方详情加载失败')
      }
      throw error
    } finally {
      if (asyncScopeAllows(scope, token, activePrescriptionId === id)) {
        loading.value = false
      }
    }
  }

  async function createPrescription(
    registrationId: string,
    body: CreatePrescriptionRequest,
  ): Promise<PrescriptionView> {
    const regId = registrationId.trim()
    const requestSeq = scope.seq
    activeRegistrationId = regId
    const writeId = ++writeSeq
    const key = stableWriteKey(createBag, { action: 'createPrescription', registrationId: regId, body })
    submitting.value = true
    errorMessage.value = ''
    try {
      const created = await prescriptionApi.createPrescription(regId, body, key)
      resetWriteKey(createBag)
      if (stillRegistration(regId, requestSeq)) {
        activePrescriptionId = created.prescriptionId
        currentPrescription.value = created
        rememberPrescription(created)
        lastInteractionUnchecked.value = Boolean(created.interactionUnchecked)
        lastInteractionWarnings.value = Array.isArray(created.interactionWarnings)
          ? [...created.interactionWarnings]
          : []
      }
      return created
    } catch (error) {
      const message = toErrorMessage(error, '处方创建失败')
      if (isPrescriptionConflict(error) && stillRegistration(regId, requestSeq)) {
        errorMessage.value = message
        await refreshAfterConflict(regId, '', requestSeq)
        if (stillRegistration(regId, requestSeq)) {
          errorMessage.value = message
        }
      } else if (stillRegistration(regId, requestSeq)) {
        errorMessage.value = message
      }
      throw error
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  /** 保存前获取审核建议并显示在处方助手框；不保存处方。 */
  async function requestAdvice(
    registrationId: string,
    body: CreatePrescriptionRequest,
  ): Promise<string> {
    const regId = registrationId.trim()
    const requestSeq = scope.seq
    activeRegistrationId = regId
    const key = stableWriteKey(createBag, { action: 'prescriptionAdvice', registrationId: regId, body })
    adviceLoading.value = true
    errorMessage.value = ''
    try {
      const advice = await prescriptionApi.fetchPrescriptionAdvice(regId, body, key)
      const message = advice.assistantMessage?.trim() ?? ''
      if (stillRegistration(regId, requestSeq)) {
        lastAssistantMessage.value = message
      }
      return message
    } catch (error) {
      if (stillRegistration(regId, requestSeq)) {
        errorMessage.value = toErrorMessage(error, '审核建议获取失败')
      }
      throw error
    } finally {
      adviceLoading.value = false
    }
  }

  async function cancel(
    prescriptionId: string,
    body: CancelPrescriptionRequest,
  ): Promise<PrescriptionView> {
    const id = prescriptionId.trim()
    const requestSeq = scope.seq
    const contextRegistration = activeRegistrationId
    activePrescriptionId = id
    const writeId = ++writeSeq
    const key = stableWriteKey(cancelBag, { action: 'cancel', prescriptionId: id, body })
    submitting.value = true
    errorMessage.value = ''
    try {
      const view = await prescriptionApi.cancelPrescription(id, body, key)
      resetWriteKey(cancelBag)
      if (stillPrescription(contextRegistration, id, requestSeq)) {
        currentPrescription.value = view
        rememberPrescription(view)
      }
      return view
    } catch (error) {
      const message = toErrorMessage(error, '处方取消失败')
      if (isPrescriptionConflict(error) && stillPrescription(contextRegistration, id, requestSeq)) {
        errorMessage.value = message
        await refreshAfterConflict(contextRegistration, id, requestSeq)
        if (stillPrescription(contextRegistration, id, requestSeq)) {
          errorMessage.value = message
        }
      } else if (stillPrescription(contextRegistration, id, requestSeq)) {
        errorMessage.value = message
      }
      throw error
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  async function archiveEmr(prescriptionId: string): Promise<ArchivePrescriptionEmrView> {
    const id = prescriptionId.trim()
    const requestSeq = scope.seq
    const contextRegistration = activeRegistrationId
    activePrescriptionId = id
    const writeId = ++writeSeq
    const key = stableWriteKey(archiveBag, { action: 'archiveEmr', prescriptionId: id })
    submitting.value = true
    errorMessage.value = ''
    try {
      const archive = await prescriptionApi.archivePrescriptionEmr(id, key)
      resetWriteKey(archiveBag)
      if (stillPrescription(contextRegistration, id, requestSeq)) {
        lastArchive.value = archive
      }
      return archive
    } catch (error) {
      const message = toErrorMessage(error, '病历归档失败')
      if (isPrescriptionConflict(error) && stillPrescription(contextRegistration, id, requestSeq)) {
        errorMessage.value = message
        await refreshAfterConflict(contextRegistration, id, requestSeq)
        if (stillPrescription(contextRegistration, id, requestSeq)) {
          errorMessage.value = message
        }
      } else if (stillPrescription(contextRegistration, id, requestSeq)) {
        errorMessage.value = message
      }
      throw error
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  async function checkIn(prescriptionNo: string): Promise<PharmacyCheckInView> {
    const rxNo = prescriptionNo.trim()
    const known = prescriptions.value.find((item) => item.prescriptionNo === rxNo)
      ?? (currentPrescription.value?.prescriptionNo === rxNo ? currentPrescription.value : undefined)
    const requestSeq = scope.seq
    const contextRegistration = known?.registrationId ?? activeRegistrationId
    const contextPrescription = known?.prescriptionId ?? activePrescriptionId
    if (known) {
      activeRegistrationId = known.registrationId
      activePrescriptionId = known.prescriptionId
    }
    const writeId = ++writeSeq
    const key = stableWriteKey(checkInBag, {
      action: 'checkIn',
      prescriptionNo: rxNo,
      prescriptionId: contextPrescription,
    })
    submitting.value = true
    errorMessage.value = ''
    try {
      const view = await prescriptionApi.checkInPrescription(rxNo, key)
      resetWriteKey(checkInBag)
      if (stillPrescription(contextRegistration, contextPrescription, requestSeq)) {
        lastCheckIn.value = view
        const patch = (item: PrescriptionView): PrescriptionView =>
          item.prescriptionId === view.prescriptionId || item.prescriptionNo === view.prescriptionNo
            ? {
              ...item,
              pharmacyStatus: view.pharmacyStatus,
              checkInTime: view.checkedInAt ?? item.checkInTime,
            }
            : item
        prescriptions.value = prescriptions.value.map(patch)
        if (currentPrescription.value) {
          currentPrescription.value = patch(currentPrescription.value)
        }
      }
      return view
    } catch (error) {
      const message = toErrorMessage(error, '药房签到失败')
      if (isPrescriptionConflict(error)
        && stillPrescription(contextRegistration, contextPrescription, requestSeq)) {
        errorMessage.value = message
        await refreshAfterConflict(contextRegistration, contextPrescription, requestSeq)
        if (stillPrescription(contextRegistration, contextPrescription, requestSeq)) {
          errorMessage.value = message
        }
      } else if (stillPrescription(contextRegistration, contextPrescription, requestSeq)) {
        errorMessage.value = message
      }
      throw error
    } finally {
      if (writeId === writeSeq) {
        submitting.value = false
      }
    }
  }

  function canOperatePrescription(status: string | null | undefined): boolean {
    return canOperatePrescriptionStatus(status)
  }

  return {
    prescriptions,
    currentPrescription,
    lastArchive,
    lastCheckIn,
    lastInteractionUnchecked,
    lastInteractionWarnings,
    lastAssistantMessage,
    adviceLoading,
    loading,
    submitting,
    errorMessage,
    loadByRegistration,
    loadDetail,
    createPrescription,
    requestAdvice,
    cancel,
    archiveEmr,
    checkIn,
    canOperatePrescription,
    resetContext,
    dispose,
  }
}

export type OutpatientPrescriptionStation = ReturnType<typeof useOutpatientPrescription>
