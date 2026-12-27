import { computed, getCurrentInstance, onUnmounted, ref } from 'vue'
import * as emrApi from '../api/emr'
import type { EmrPatientBox, EmrTimelineItem } from '../api/emr'
import * as allergyApi from '../api/allergy'
import type { AllergyProfileView } from '../api/allergy'
import {
  asyncScopeAllows,
  createAsyncScope,
  disposeAsyncScope,
  nextAsyncToken,
  toErrorMessage,
} from './clinicalAsync'
import { sortEmrTimelineItems } from '../components/emr/emrPatientTimeline'

export type { EmrPatientBox, EmrTimelineItem, PatientEmrTimeline } from '../api/emr'

export type PreferredEncounterIdSource = () => string | null | undefined

export interface EmrTimelineAllergyContext {
  purpose: string
  encounterId?: string
  registrationId?: string
}

export interface EmrTimelineOptions {
  preferredPatientId?: () => string | null | undefined
  allergyContext?: (box: EmrPatientBox) => EmrTimelineAllergyContext
}

export function useEmrPatientTimeline(
  preferredEncounterIdSource?: PreferredEncounterIdSource,
  options?: EmrTimelineOptions,
) {
  const patients = ref<EmrPatientBox[]>([])
  const loadingPatients = ref(false)
  const patientsError = ref('')
  const selectedPatientId = ref('')
  const timeline = ref<EmrTimelineItem[]>([])
  const timelineLoading = ref(false)
  const timelineError = ref('')
  const allergyProfile = ref<AllergyProfileView | null>(null)
  const allergyLoading = ref(false)
  const allergyError = ref('')

  const patientsScope = createAsyncScope()
  const detailScope = createAsyncScope()

  const selectedPatient = computed(() => (
    patients.value.find((item) => item.patientId === selectedPatientId.value) ?? null
  ))

  function clearSelection() {
    nextAsyncToken(detailScope)
    selectedPatientId.value = ''
    timeline.value = []
    timelineError.value = ''
    timelineLoading.value = false
    allergyProfile.value = null
    allergyError.value = ''
    allergyLoading.value = false
  }

  async function selectPatient(box: EmrPatientBox): Promise<void> {
    const token = nextAsyncToken(detailScope)
    const changed = selectedPatientId.value !== box.patientId
    selectedPatientId.value = box.patientId
    timelineError.value = ''
    allergyError.value = ''
    if (changed) {
      timeline.value = []
      allergyProfile.value = null
    }
    timelineLoading.value = true
    allergyLoading.value = true
    const isCurrent = () => asyncScopeAllows(
      detailScope,
      token,
      selectedPatientId.value === box.patientId,
    )
    try {
      const allergyParams = options?.allergyContext?.(box) ?? {
        purpose: 'INPATIENT_RECORD',
        encounterId: box.encounterId,
      }
      const [timelineResult, allergyResult] = await Promise.allSettled([
        emrApi.fetchPatientEmrTimeline(box.patientId),
        allergyApi.getAllergyProfile(box.patientId, allergyParams),
      ])
      if (!isCurrent()) {
        return
      }
      if (timelineResult.status === 'fulfilled') {
        timeline.value = sortEmrTimelineItems(timelineResult.value?.items ?? [])
        timelineError.value = ''
      } else {
        timeline.value = []
        timelineError.value = toErrorMessage(timelineResult.reason, '患者病历时间轴加载失败')
      }
      if (allergyResult.status === 'fulfilled') {
        allergyProfile.value = allergyResult.value ?? null
        allergyError.value = ''
      } else {
        allergyProfile.value = null
        allergyError.value = toErrorMessage(allergyResult.reason, '过敏史加载失败')
      }
    } finally {
      if (isCurrent()) {
        timelineLoading.value = false
        allergyLoading.value = false
      }
    }
  }

  function resolvePreferredEncounterId(preferredEncounterId?: string | null): string {
    const raw = preferredEncounterId !== undefined && preferredEncounterId !== null
      ? preferredEncounterId
      : preferredEncounterIdSource?.()
    return typeof raw === 'string' ? raw.trim() : ''
  }

  function findPreferredPatientBox(preferredEncounterId?: string | null): EmrPatientBox | null {
    const preferred = resolvePreferredEncounterId(preferredEncounterId)
    if (preferred) {
      return patients.value.find((item) => item.encounterId === preferred) ?? null
    }
    const rawPatientId = options?.preferredPatientId?.()
    const preferredPatientId = typeof rawPatientId === 'string' ? rawPatientId.trim() : ''
    if (preferredPatientId) {
      return patients.value.find((item) => item.patientId === preferredPatientId) ?? null
    }
    return null
  }

  /** 按 encounterId 切换患者盒子（AI navigate 带 query 跳转 /emr 时使用）；匹配不到返回 false。 */
  async function selectEncounter(encounterId?: string | null): Promise<boolean> {
    const box = findPreferredPatientBox(encounterId)
    if (!box) {
      return false
    }
    if (selectedPatientId.value !== box.patientId) {
      await selectPatient(box)
    }
    return true
  }

  async function loadPatients(preferredEncounterId?: string): Promise<void> {
    const token = nextAsyncToken(patientsScope)
    loadingPatients.value = true
    patientsError.value = ''
    try {
      const rows = await emrApi.fetchEmrPatients()
      if (!asyncScopeAllows(patientsScope, token, true)) {
        return
      }
      patients.value = Array.isArray(rows) ? rows : []
      if (patients.value.length === 0) {
        clearSelection()
        return
      }
      // 优先匹配 route.query.encounterId / 传入的 preferred encounterId；匹配不到再保留现有选择或回退首个患者
      const preferred = findPreferredPatientBox(preferredEncounterId)
      const existing = patients.value.find((item) => item.patientId === selectedPatientId.value)
      await selectPatient(preferred ?? existing ?? patients.value[0])
    } catch (error) {
      if (asyncScopeAllows(patientsScope, token, true)) {
        patientsError.value = toErrorMessage(error, '患者列表加载失败')
      }
    } finally {
      if (asyncScopeAllows(patientsScope, token, true)) {
        loadingPatients.value = false
      }
    }
  }

  async function refreshSelected(): Promise<void> {
    const box = selectedPatient.value
    if (!box) {
      return
    }
    await selectPatient(box)
  }

  function dispose() {
    disposeAsyncScope(patientsScope)
    disposeAsyncScope(detailScope)
    loadingPatients.value = false
    timelineLoading.value = false
    allergyLoading.value = false
  }

  if (getCurrentInstance()) {
    onUnmounted(dispose)
  }

  return {
    patients,
    loadingPatients,
    patientsError,
    selectedPatientId,
    selectedPatient,
    timeline,
    timelineLoading,
    timelineError,
    allergyProfile,
    allergyLoading,
    allergyError,
    loadPatients,
    selectPatient,
    selectEncounter,
    refreshSelected,
    dispose,
  }
}
