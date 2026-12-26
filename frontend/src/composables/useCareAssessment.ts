import { ref } from 'vue'
import { ApiError } from '../api/client'
import * as careAssessmentApi from '../api/careAssessment'
import * as configApi from '../api/config'
import * as encounterApi from '../api/encounters'
import type {
  CareLevelAssessment,
  CareLevelAssessmentOverview,
  ConfirmServiceRecommendationBody,
  ConfirmServiceRecommendationResult,
  CreateCareLevelAssessmentBody,
  ServiceRecommendation,
} from '../api/careAssessment'
import type { CareLevel } from '../api/config'
import type { Encounter } from '../api/encounters'
import { emptyWriteKey, resetWriteKey, stableWriteKey, type WriteKeyBag } from '../utils/stableWriteKey'

export type {
  CareLevel,
  CareLevelAssessment,
  CareLevelAssessmentOverview,
  Encounter,
  ServiceRecommendation,
}

function messageOf(error: unknown): string {
  if (error instanceof ApiError) {
    return error.message
  }
  return error instanceof Error ? error.message : '请求失败'
}

/**
 * issue #23：护理级别分期评估 + 按病情服务推荐。
 * 患者取当前病区在院 encounter；级别字典复用 config/care-levels。
 * 写接口一律 stableWriteKey 幂等：同一负载重试复用同键，成功后换键。
 */
export function useCareAssessment() {
  const patients = ref<Encounter[]>([])
  const selectedEncounterId = ref('')
  const careLevels = ref<CareLevel[]>([])
  const overview = ref<CareLevelAssessmentOverview | null>(null)
  const recommendation = ref<ServiceRecommendation | null>(null)
  const loading = ref(false)
  const saving = ref(false)
  const errorMessage = ref('')
  const lastErrorCode = ref<number | null>(null)
  const assessBag: WriteKeyBag = emptyWriteKey()
  const generateBag: WriteKeyBag = emptyWriteKey()
  const confirmBag: WriteKeyBag = emptyWriteKey()
  // 切换患者/病区后丢弃过期响应，避免旧患者评估串到新患者界面。
  let requestSeq = 0

  function remember(error: unknown) {
    lastErrorCode.value = error instanceof ApiError ? error.code : null
    errorMessage.value = messageOf(error)
  }

  function clearError() {
    errorMessage.value = ''
    lastErrorCode.value = null
  }

  /** 加载病区在院患者；保留仍有效的已选患者，否则默认首位。 */
  async function loadPatients(wardId: string) {
    const seq = ++requestSeq
    loading.value = true
    clearError()
    try {
      const page = await encounterApi.fetchEncounters({
        status: 'IN_HOSPITAL',
        wardId: wardId || undefined,
        page: 1,
        size: encounterApi.PATIENT_LIST_PAGE_SIZE,
      })
      if (seq !== requestSeq) return patients.value
      patients.value = page.items
      if (!page.items.some((item) => item.encounterId === selectedEncounterId.value)) {
        selectedEncounterId.value = page.items[0]?.encounterId ?? ''
        overview.value = null
        recommendation.value = null
      }
      return patients.value
    } catch (error) {
      if (seq === requestSeq) {
        patients.value = []
        remember(error)
      }
      throw error
    } finally {
      if (seq === requestSeq) loading.value = false
    }
  }

  function selectPatient(encounterId: string) {
    if (selectedEncounterId.value === encounterId) return
    selectedEncounterId.value = encounterId
    overview.value = null
    recommendation.value = null
    requestSeq += 1
  }

  async function loadCareLevels() {
    if (careLevels.value.length > 0) return careLevels.value
    clearError()
    try {
      careLevels.value = await configApi.fetchCareLevels()
      return careLevels.value
    } catch (error) {
      remember(error)
      throw error
    }
  }

  async function loadOverview(encounterId: string) {
    const seq = ++requestSeq
    loading.value = true
    clearError()
    try {
      const result = await careAssessmentApi.fetchCareLevelAssessments(encounterId)
      if (seq === requestSeq && selectedEncounterId.value === encounterId) {
        overview.value = result
      }
      return result
    } catch (error) {
      if (seq === requestSeq) remember(error)
      throw error
    } finally {
      if (seq === requestSeq) loading.value = false
    }
  }

  /** 提交评估后刷新 overview（当前评估 + 历史时间线 + 新建议）。 */
  async function submitAssessment(
    encounterId: string,
    body: CreateCareLevelAssessmentBody,
  ): Promise<CareLevelAssessment> {
    saving.value = true
    clearError()
    try {
      const key = stableWriteKey(assessBag, { encounterId, ...body })
      const saved = await careAssessmentApi.createCareLevelAssessment(encounterId, body, key)
      resetWriteKey(assessBag)
      await loadOverview(encounterId)
      return saved
    } catch (error) {
      remember(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  async function generateRecommendation(encounterId: string): Promise<ServiceRecommendation> {
    const seq = ++requestSeq
    saving.value = true
    clearError()
    try {
      const key = stableWriteKey(generateBag, { encounterId, action: 'service-recommendations' })
      const result = await careAssessmentApi.generateServiceRecommendations(encounterId, key)
      resetWriteKey(generateBag)
      if (seq === requestSeq && selectedEncounterId.value === encounterId) {
        recommendation.value = result
      }
      return result
    } catch (error) {
      if (seq === requestSeq) remember(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  /** 确认推荐生成护理任务；成功后清空当前推荐，调用方刷新任务列表。 */
  async function confirmRecommendation(
    encounterId: string,
    body: ConfirmServiceRecommendationBody,
  ): Promise<ConfirmServiceRecommendationResult> {
    saving.value = true
    clearError()
    try {
      const key = stableWriteKey(confirmBag, { encounterId, ...body })
      const result = await careAssessmentApi.confirmServiceRecommendations(encounterId, body, key)
      resetWriteKey(confirmBag)
      recommendation.value = null
      return result
    } catch (error) {
      remember(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  return {
    patients,
    selectedEncounterId,
    careLevels,
    overview,
    recommendation,
    loading,
    saving,
    errorMessage,
    lastErrorCode,
    loadPatients,
    selectPatient,
    loadCareLevels,
    loadOverview,
    submitAssessment,
    generateRecommendation,
    confirmRecommendation,
  }
}
