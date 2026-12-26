import { ref } from 'vue'
import * as admissionApi from '../api/admissions'
import { toUserErrorMessage } from '../utils/userErrorMessage'
import * as bedApi from '../api/beds'
import * as configApi from '../api/config'
import * as encounterApi from '../api/encounters'
import type { BedAssignment } from '../api/beds'
import type { BedResource, Ward } from '../api/config'
import type {
  AdmitEncounterBody,
  DoctorAssignment,
  DoctorAssignmentBody,
  DoctorRecommendation,
  DoctorRecommendationRequest,
  Encounter,
  InpatientSummary,
  TimelineEvent,
  TransferEncounterBody,
} from '../api/encounters'

function writeKey(prefix: string): string {
  const random = globalThis.crypto?.randomUUID?.() ?? `${Date.now()}${Math.random()}`
  return `${prefix}${random}`.replace(/[^A-Za-z0-9]/g, '').slice(0, 64)
}

function clockText(): string {
  const now = new Date()
  const hours = String(now.getHours()).padStart(2, '0')
  const minutes = String(now.getMinutes()).padStart(2, '0')
  const seconds = String(now.getSeconds()).padStart(2, '0')
  return `${hours}:${minutes}:${seconds}`
}

export function useWorkbench() {
  const inHospitalCount = ref(0)
  const preAdmissionCount = ref(0)
  const pendingAcceptCount = ref(0)
  const emptyBedCount = ref(0)
  const encounters = ref<Encounter[]>([])
  const wards = ref<Ward[]>([])
  const wardBeds = ref<BedResource[]>([])
  const lastLoadedAt = ref<string | null>(null)
  const detail = ref<Encounter | null>(null)
  const summary = ref<InpatientSummary | null>(null)
  const timeline = ref<TimelineEvent[]>([])
  const bedHistory = ref<BedAssignment[]>([])
  const doctorAssignments = ref<DoctorAssignment[]>([])
  const recommendation = ref<DoctorRecommendation | null>(null)
  const loading = ref(false)
  const saving = ref(false)
  const errorMessage = ref('')
  let wardDirectorySeq = 0
  let lastAllowedWardIds: readonly string[] | undefined

  async function loadOverview() {
    loading.value = true
    errorMessage.value = ''
    try {
      const [inHospital, preAdmission, pending, beds] = await Promise.all([
        encounterApi.fetchEncounters({ status: 'IN_HOSPITAL', page: 1, size: encounterApi.PATIENT_LIST_PAGE_SIZE }),
        encounterApi.fetchEncounters({ status: 'PRE_ADMISSION', page: 1, size: encounterApi.PATIENT_LIST_PAGE_SIZE }),
        admissionApi.fetchApplications({ status: 'SUBMITTED', page: 1, size: 1 }),
        bedApi.fetchBedAvailability({ page: 1, size: 1 }),
      ])
      inHospitalCount.value = inHospital.total
      preAdmissionCount.value = preAdmission.total
      pendingAcceptCount.value = pending.total
      emptyBedCount.value = beds.total
      encounters.value = [...inHospital.items, ...preAdmission.items]
      lastLoadedAt.value = clockText()
    } catch (error) {
      errorMessage.value = toUserErrorMessage(error, '请求失败')
      throw error
    } finally {
      loading.value = false
    }
  }

  async function loadWardBedDirectory(allowedWardIds?: readonly string[]) {
    lastAllowedWardIds = allowedWardIds ? [...allowedWardIds] : undefined
    const seq = ++wardDirectorySeq
    try {
      const allWards = await configApi.fetchWards()
      if (seq !== wardDirectorySeq) {
        return
      }
      let visibleWards = Array.isArray(allWards) ? allWards : []
      if (allowedWardIds && allowedWardIds.length > 0) {
        const allowed = new Set(
          allowedWardIds
            .map((id) => String(id ?? '').trim())
            .filter((id) => id.length > 0),
        )
        if (allowed.size > 0) {
          const matched = visibleWards.filter((ward) =>
            allowed.has(String(ward.wardId)) || allowed.has(String(ward.wardCode)))
          if (matched.length > 0) {
            visibleWards = matched
          }
        }
      }
      const settled = await Promise.allSettled(
        visibleWards.map((ward) => bedApi.fetchWardBeds(ward.wardId)),
      )
      if (seq !== wardDirectorySeq) {
        return
      }
      const collected: BedResource[] = []
      for (const result of settled) {
        if (result.status === 'fulfilled' && Array.isArray(result.value)) {
          collected.push(...result.value)
        }
      }
      wards.value = visibleWards
      wardBeds.value = collected
    } catch {
      if (seq === wardDirectorySeq) {
        wards.value = []
        wardBeds.value = []
      }
    }
  }

  async function openEncounter(encounterId: string) {
    loading.value = true
    errorMessage.value = ''
    try {
      const [row, events, history, doctors, overview] = await Promise.all([
        encounterApi.fetchEncounter(encounterId),
        encounterApi.fetchTimeline(encounterId, { page: 1, size: 20 }),
        encounterApi.fetchBedAssignments(encounterId),
        encounterApi.fetchDoctorAssignments(encounterId),
        encounterApi.fetchSummary(encounterId),
      ])
      detail.value = row
      timeline.value = events.items
      bedHistory.value = history
      doctorAssignments.value = doctors
      summary.value = overview
    } catch (error) {
      errorMessage.value = toUserErrorMessage(error, '请求失败')
      throw error
    } finally {
      loading.value = false
    }
  }

  async function refreshAfterWrite(encounterId: string) {
    try {
      await openEncounter(encounterId)
    } catch {
      errorMessage.value = ''
    }
    try {
      await loadOverview()
    } catch {
      errorMessage.value = ''
    }
    void loadWardBedDirectory(lastAllowedWardIds)
  }

  async function admit(encounterId: string, body: AdmitEncounterBody, idempotencyKey?: string) {
    saving.value = true
    errorMessage.value = ''
    try {
      const updated = await encounterApi.admitEncounter(encounterId, body, idempotencyKey ?? writeKey('adm'))
      detail.value = updated
      await refreshAfterWrite(updated.encounterId)
      return updated
    } catch (error) {
      errorMessage.value = toUserErrorMessage(error, '请求失败')
      throw error
    } finally {
      saving.value = false
    }
  }

  async function transfer(encounterId: string, body: TransferEncounterBody, idempotencyKey?: string) {
    saving.value = true
    errorMessage.value = ''
    try {
      const updated = await encounterApi.transferEncounter(encounterId, body, idempotencyKey ?? writeKey('trf'))
      detail.value = updated
      await refreshAfterWrite(updated.encounterId)
      return updated
    } catch (error) {
      errorMessage.value = toUserErrorMessage(error, '请求失败')
      throw error
    } finally {
      saving.value = false
    }
  }

  async function reissue(encounterId: string, reason: string, version?: number, idempotencyKey?: string) {
    saving.value = true
    errorMessage.value = ''
    try {
      const created = await encounterApi.reissueInpatientNo(
        encounterId,
        { reason, version },
        idempotencyKey ?? writeKey('rip'),
      )
      recommendation.value = null
      detail.value = created
      await refreshAfterWrite(created.encounterId)
      return created
    } catch (error) {
      errorMessage.value = toUserErrorMessage(error, '请求失败')
      throw error
    } finally {
      saving.value = false
    }
  }

  async function recommendDoctor(encounterId: string, body: DoctorRecommendationRequest = {}, idempotencyKey?: string) {
    saving.value = true
    errorMessage.value = ''
    try {
      const request: DoctorRecommendationRequest = {
        departmentId: body.departmentId ?? detail.value?.admittingDepartmentId,
        includeWorkload: body.includeWorkload ?? true,
      }
      if (body.specialtyCode) {
        request.specialtyCode = body.specialtyCode
      }
      recommendation.value = await encounterApi.recommendDoctors(encounterId, request, idempotencyKey ?? writeKey('drc'))
      return recommendation.value
    } catch (error) {
      errorMessage.value = toUserErrorMessage(error, '请求失败')
      throw error
    } finally {
      saving.value = false
    }
  }

  async function assignDoctor(encounterId: string, body: DoctorAssignmentBody, idempotencyKey?: string) {
    saving.value = true
    errorMessage.value = ''
    try {
      const assigned = await encounterApi.assignDoctor(encounterId, body, idempotencyKey ?? writeKey('das'))
      if (body.recommendationId) {
        recommendation.value = null
      }
      const [events, doctors] = await Promise.all([
        encounterApi.fetchTimeline(encounterId, { page: 1, size: 20 }),
        encounterApi.fetchDoctorAssignments(encounterId),
      ])
      timeline.value = events.items
      doctorAssignments.value = doctors
      return assigned
    } catch (error) {
      errorMessage.value = toUserErrorMessage(error, '请求失败')
      throw error
    } finally {
      saving.value = false
    }
  }

  async function acceptDoctor(assignmentId: string, encounterId: string, version?: number, idempotencyKey?: string) {
    saving.value = true
    errorMessage.value = ''
    try {
      const accepted = await encounterApi.acceptDoctorAssignment(
        assignmentId,
        { version },
        idempotencyKey ?? writeKey('dac'),
      )
      const [events, doctors] = await Promise.all([
        encounterApi.fetchTimeline(encounterId, { page: 1, size: 20 }),
        encounterApi.fetchDoctorAssignments(encounterId),
      ])
      timeline.value = events.items
      doctorAssignments.value = doctors
      return accepted
    } catch (error) {
      errorMessage.value = toUserErrorMessage(error, '请求失败')
      throw error
    } finally {
      saving.value = false
    }
  }

  async function confirmDoctor(assignmentId: string, encounterId: string, version?: number, idempotencyKey?: string) {
    saving.value = true
    errorMessage.value = ''
    try {
      const confirmed = await encounterApi.confirmDoctorAssignment(
        assignmentId,
        { version },
        idempotencyKey ?? writeKey('dcf'),
      )
      const [events, doctors] = await Promise.all([
        encounterApi.fetchTimeline(encounterId, { page: 1, size: 20 }),
        encounterApi.fetchDoctorAssignments(encounterId),
      ])
      timeline.value = events.items
      doctorAssignments.value = doctors
      return confirmed
    } catch (error) {
      errorMessage.value = toUserErrorMessage(error, '请求失败')
      throw error
    } finally {
      saving.value = false
    }
  }

  async function rejectDoctor(
    assignmentId: string,
    encounterId: string,
    reason: string,
    version?: number,
    idempotencyKey?: string,
  ) {
    saving.value = true
    errorMessage.value = ''
    try {
      const rejected = await encounterApi.rejectDoctorAssignment(
        assignmentId,
        { reason, version },
        idempotencyKey ?? writeKey('drj'),
      )
      const [events, doctors] = await Promise.all([
        encounterApi.fetchTimeline(encounterId, { page: 1, size: 20 }),
        encounterApi.fetchDoctorAssignments(encounterId),
      ])
      timeline.value = events.items
      doctorAssignments.value = doctors
      return rejected
    } catch (error) {
      errorMessage.value = toUserErrorMessage(error, '请求失败')
      throw error
    } finally {
      saving.value = false
    }
  }

  return {
    inHospitalCount,
    preAdmissionCount,
    pendingAcceptCount,
    emptyBedCount,
    encounters,
    wards,
    wardBeds,
    lastLoadedAt,
    detail,
    summary,
    timeline,
    bedHistory,
    doctorAssignments,
    recommendation,
    loading,
    saving,
    errorMessage,
    loadOverview,
    loadWardBedDirectory,
    openEncounter,
    admit,
    transfer,
    reissue,
    recommendDoctor,
    assignDoctor,
    acceptDoctor,
    confirmDoctor,
    rejectDoctor,
  }
}
