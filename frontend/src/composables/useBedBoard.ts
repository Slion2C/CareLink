import { ref } from 'vue'
import { ApiError } from '../api/client'
import * as bedApi from '../api/beds'
import * as configApi from '../api/config'
import * as encounterApi from '../api/encounters'
import type { AssignBedBody, BedAssignment, BedCandidate, BedRecommendationRequest, TemporaryBedBody } from '../api/beds'
import type { BedResource, Ward } from '../api/config'
import type { Encounter, TransferEncounterBody } from '../api/encounters'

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

function liveAssignmentId(rows: BedAssignment[], preferredBedId?: string): string {
  const live = rows.filter((row) => row.status === 'RESERVED' || row.status === 'ACTIVE')
  const matched = preferredBedId ? live.find((row) => row.bedId === preferredBedId) : undefined
  if (matched) {
    return matched.assignmentId
  }
  if (live.length === 1) {
    return live[0].assignmentId
  }
  if (live.length === 0) {
    throw new Error('当前患者没有可释放的有效床位分配')
  }
  throw new Error('存在多条有效床位分配，请先点选对应床位')
}

export function useBedBoard() {
  const wards = ref<Ward[]>([])
  const selectedWardId = ref('')
  const beds = ref<BedResource[]>([])
  const encounters = ref<Encounter[]>([])
  const recommendations = ref<BedCandidate[]>([])
  const loading = ref(false)
  const saving = ref(false)
  const errorMessage = ref('')
  const lastErrorCode = ref<number | null>(null)

  function remember(error: unknown) {
    lastErrorCode.value = error instanceof ApiError ? error.code : null
    errorMessage.value = messageOf(error)
  }

  async function loadWards() {
    loading.value = true
    errorMessage.value = ''
    lastErrorCode.value = null
    try {
      wards.value = await configApi.fetchWards()
    } catch (error) {
      remember(error)
      throw error
    } finally {
      loading.value = false
    }
  }

  async function selectWard(wardId: string) {
    selectedWardId.value = wardId
    loading.value = true
    errorMessage.value = ''
    try {
      beds.value = await bedApi.fetchWardBeds(wardId)
    } catch (error) {
      beds.value = []
      remember(error)
      throw error
    } finally {
      loading.value = false
    }
  }

  async function pullEncounters() {
    const wardId = selectedWardId.value || undefined
    const [pre, inside] = await Promise.all([
      encounterApi.fetchEncounters({ status: 'PRE_ADMISSION', page: 1, size: 20 }),
      encounterApi.fetchEncounters({ status: 'IN_HOSPITAL', wardId, page: 1, size: 20 }),
    ])
    encounters.value = [...pre.items, ...inside.items]
  }

  async function loadEncounters() {
    loading.value = true
    errorMessage.value = ''
    try {
      await pullEncounters()
    } catch (error) {
      encounters.value = []
      remember(error)
      throw error
    } finally {
      loading.value = false
    }
  }

  async function runRecommend(encounterId: string, body: BedRecommendationRequest = {}, idempotencyKey?: string) {
    saving.value = true
    errorMessage.value = ''
    lastErrorCode.value = null
    try {
      const result = await bedApi.recommendBeds(encounterId, body, idempotencyKey ?? writeKey('rec'))
      recommendations.value = result.candidates
      return result
    } catch (error) {
      remember(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  async function assignBedToEncounter(encounterId: string, body: AssignBedBody, idempotencyKey?: string) {
    saving.value = true
    errorMessage.value = ''
    lastErrorCode.value = null
    try {
      const assigned = await bedApi.assignBed(encounterId, body, idempotencyKey ?? writeKey('asg'))
      if (selectedWardId.value) {
        beds.value = await bedApi.fetchWardBeds(selectedWardId.value)
      }
      await pullEncounters().catch(() => undefined)
      return assigned
    } catch (error) {
      remember(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  async function releaseAssignment(assignmentId: string, reason: string, idempotencyKey?: string) {
    saving.value = true
    errorMessage.value = ''
    lastErrorCode.value = null
    try {
      const released = await bedApi.releaseBed(assignmentId, { reason }, idempotencyKey ?? writeKey('rel'))
      if (selectedWardId.value) {
        beds.value = await bedApi.fetchWardBeds(selectedWardId.value)
      }
      return released
    } catch (error) {
      remember(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  async function releaseEncounterBed(
    encounterId: string,
    reason: string,
    preferredBedId?: string,
    idempotencyKey?: string,
  ) {
    errorMessage.value = ''
    lastErrorCode.value = null
    try {
      const rows = await encounterApi.fetchEncounterBedAssignments(encounterId)
      const assignmentId = liveAssignmentId(rows, preferredBedId)
      const released = await releaseAssignment(assignmentId, reason, idempotencyKey)
      await pullEncounters().catch(() => undefined)
      return released
    } catch (error) {
      if (!errorMessage.value) {
        remember(error)
      }
      throw error
    }
  }

  async function createTempBed(body: TemporaryBedBody, idempotencyKey?: string) {
    if (!selectedWardId.value) {
      errorMessage.value = '请先选择病区'
      throw new Error(errorMessage.value)
    }
    saving.value = true
    errorMessage.value = ''
    lastErrorCode.value = null
    try {
      const created = await bedApi.createTemporaryBed(selectedWardId.value, body, idempotencyKey ?? writeKey('tmp'))
      beds.value = await bedApi.fetchWardBeds(selectedWardId.value)
      return created
    } catch (error) {
      remember(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  async function transferBed(encounterId: string, body: TransferEncounterBody, idempotencyKey?: string) {
    saving.value = true
    errorMessage.value = ''
    lastErrorCode.value = null
    try {
      const moved = await bedApi.transferEncounter(encounterId, body, idempotencyKey ?? writeKey('trf'))
      if (selectedWardId.value) {
        beds.value = await bedApi.fetchWardBeds(selectedWardId.value)
      }
      await pullEncounters().catch(() => undefined)
      return moved
    } catch (error) {
      remember(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  return {
    wards,
    selectedWardId,
    beds,
    encounters,
    recommendations,
    loading,
    saving,
    errorMessage,
    lastErrorCode,
    loadWards,
    selectWard,
    loadEncounters,
    runRecommend,
    assignBedToEncounter,
    releaseAssignment,
    releaseEncounterBed,
    createTempBed,
    transferBed,
  }
}
