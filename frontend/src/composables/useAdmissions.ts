import { ref } from 'vue'
import { ApiError } from '../api/client'
import * as admissionApi from '../api/admissions'
import type {
  AcceptApplicationBody,
  AdmissionApplication,
  AdmissionQuery,
  CreateAdmissionBody,
  PlacementRecommendation,
  PlacementRecommendationRequest,
} from '../api/admissions'

function writeKey(prefix: string): string {
  const random = globalThis.crypto?.randomUUID?.() ?? `${Date.now()}${Math.random()}`
  return `${prefix}${random}`.replace(/[^A-Za-z0-9]/g, '').slice(0, 64)
}

function messageOf(error: unknown): string {
  if (error instanceof ApiError) {
    return error.message
  }
  return error instanceof Error ? error.message : '请求失败'
}

export function useAdmissions() {
  const applications = ref<AdmissionApplication[]>([])
  const total = ref(0)
  const loading = ref(false)
  const saving = ref(false)
  const errorMessage = ref('')
  const lastQuery = ref<AdmissionQuery | undefined>(undefined)
  const recommendation = ref<PlacementRecommendation | null>(null)
  const recommendationLoading = ref(false)
  const recommendationError = ref('')
  let recommendationSeq = 0

  function resetRecommendation() {
    recommendationSeq += 1
    recommendation.value = null
    recommendationLoading.value = false
    recommendationError.value = ''
  }

  async function loadPlacementRecommendations(
    applicationId: string,
    body?: PlacementRecommendationRequest,
    idempotencyKey?: string,
  ): Promise<PlacementRecommendation | null> {
    const seq = ++recommendationSeq
    recommendationLoading.value = true
    recommendationError.value = ''
    try {
      const result = await admissionApi.fetchPlacementRecommendations(applicationId, body, idempotencyKey)
      if (seq !== recommendationSeq) {
        return null
      }
      recommendation.value = result
      return result
    } catch (error) {
      if (seq !== recommendationSeq) {
        return null
      }
      const message = messageOf(error)
      recommendationError.value = message
      errorMessage.value = message
      throw error
    } finally {
      if (seq === recommendationSeq) {
        recommendationLoading.value = false
      }
    }
  }

  async function loadApplications(query?: AdmissionQuery) {
    if (arguments.length > 0) {
      lastQuery.value = query ? { ...query } : undefined
    }
    return fetchPage(lastQuery.value)
  }

  async function fetchPage(query?: AdmissionQuery) {
    loading.value = true
    errorMessage.value = ''
    try {
      const page = await admissionApi.fetchApplications(query)
      applications.value = page.items
      total.value = page.total
    } catch (error) {
      errorMessage.value = messageOf(error)
      throw error
    } finally {
      loading.value = false
    }
  }

  async function reloadSaved() {
    await fetchPage(lastQuery.value)
  }

  async function createDraft(body: CreateAdmissionBody, idempotencyKey?: string) {
    saving.value = true
    errorMessage.value = ''
    try {
      const created = await admissionApi.createApplication(body, idempotencyKey ?? writeKey('adm'))
      await reloadSaved()
      return created
    } catch (error) {
      errorMessage.value = messageOf(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  async function submit(application: AdmissionApplication, idempotencyKey?: string) {
    saving.value = true
    errorMessage.value = ''
    try {
      const updated = await admissionApi.submitApplication(
        application.applicationId,
        application.version,
        idempotencyKey ?? writeKey('sub'),
      )
      await reloadSaved()
      return updated
    } catch (error) {
      errorMessage.value = messageOf(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  async function accept(
    applicationId: string,
    body: AcceptApplicationBody,
    idempotencyKey?: string,
  ) {
    saving.value = true
    errorMessage.value = ''
    try {
      const accepted = await admissionApi.acceptApplication(applicationId, body, idempotencyKey ?? writeKey('acc'))
      await reloadSaved()
      return accepted
    } catch (error) {
      errorMessage.value = messageOf(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  async function reject(applicationId: string, reason: string, version?: number, idempotencyKey?: string) {
    saving.value = true
    errorMessage.value = ''
    try {
      const updated = await admissionApi.rejectApplication(
        applicationId,
        { reason, version },
        idempotencyKey ?? writeKey('rej'),
      )
      await reloadSaved()
      return updated
    } catch (error) {
      errorMessage.value = messageOf(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  async function cancel(applicationId: string, reason: string, version?: number, idempotencyKey?: string) {
    saving.value = true
    errorMessage.value = ''
    try {
      const updated = await admissionApi.cancelApplication(
        applicationId,
        { reason, version },
        idempotencyKey ?? writeKey('can'),
      )
      await reloadSaved()
      return updated
    } catch (error) {
      errorMessage.value = messageOf(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  return {
    applications,
    total,
    loading,
    saving,
    errorMessage,
    lastQuery,
    recommendation,
    recommendationLoading,
    recommendationError,
    loadPlacementRecommendations,
    resetRecommendation,
    loadApplications,
    createDraft,
    submit,
    accept,
    reject,
    cancel,
  }
}
