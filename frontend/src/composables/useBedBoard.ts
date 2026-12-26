import { ref } from 'vue'
import { ApiError } from '../api/client'
import * as bedApi from '../api/beds'
import * as configApi from '../api/config'
import * as encounterApi from '../api/encounters'
import type {
  AssignBedBody,
  BedAssignment,
  BedCandidate,
  BedRecommendationRequest,
  TemporaryBedBody,
  TransferRecommendation,
  TransferRecommendationRequest,
} from '../api/beds'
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

/** 加床方案可选日费字段（后端 AddBedOption 透出；旧响应缺失时按未定价处理）。 */
export interface AddBedOptionFee {
  estimatedDailyFee?: number | null
  standardDailyFee?: number | null
  dailyFeeDelta?: number | null
}

function moneyText(value: number): string {
  return `¥${value.toFixed(2)}`
}

/** 病房标准床日费：优先同病房正式床日费，其次同病房任意床日费；找不到返回 null。 */
export function standardFeeForRoom(
  beds: Pick<BedResource, 'roomId' | 'isAddedBed' | 'dailyFee'>[],
  roomId: string,
): number | null {
  if (!roomId) return null
  const inRoom = beds.filter((bed) => bed.roomId === roomId && bed.dailyFee != null)
  const standard = inRoom.find((bed) => !bed.isAddedBed) ?? inRoom[0]
  return standard?.dailyFee ?? null
}

/**
 * 临时加床日费提示（问题 5）：明确拟收日费与标准床差价；
 * 未填日费时提示回退标准床价计费，避免实际床位费高于预期无提示。
 */
export function tempBedFeeHint(
  dailyFee: number | null | undefined,
  standardFee: number | null | undefined,
): string {
  if (dailyFee == null) {
    return standardFee != null
      ? `未填写日费：将按该病房标准床 ${moneyText(standardFee)}/日计费`
      : '未填写日费：将按该病房标准床日费计费'
  }
  if (standardFee == null) {
    return `临时床日费 ${moneyText(dailyFee)}/日`
  }
  const delta = dailyFee - standardFee
  if (delta > 0) {
    return `临时床日费 ${moneyText(dailyFee)}/日，比标准床 ${moneyText(standardFee)}/日高 ${moneyText(delta)}/日`
  }
  if (delta < 0) {
    return `临时床日费 ${moneyText(dailyFee)}/日，比标准床 ${moneyText(standardFee)}/日低 ${moneyText(-delta)}/日`
  }
  return `临时床日费 ${moneyText(dailyFee)}/日，与标准床同价`
}

/**
 * 调配加床方案日费提示：优先后端透出的拟收/标准/差价；
 * 缺失时用用户填写的日费与患者当前日费比较，未填则提示回退目标病房标准价。
 */
export function addBedOptionFeeHint(
  option: AddBedOptionFee,
  inputDailyFee: number | null | undefined,
  currentDailyFee: number | null | undefined,
): string {
  const estimated = inputDailyFee ?? option.estimatedDailyFee ?? null
  const standard = option.standardDailyFee ?? currentDailyFee ?? null
  if (estimated == null) {
    return standard != null
      ? `未填写日费：将按目标病房标准床价计费（当前日费 ${moneyText(standard)}/日，可能高于当前）`
      : '未填写日费：将按目标病房标准床日费计费'
  }
  const delta = inputDailyFee == null && option.dailyFeeDelta != null && option.standardDailyFee != null
    ? option.dailyFeeDelta
    : standard != null ? estimated - standard : null
  if (delta == null || standard == null) {
    return `加床日费 ${moneyText(estimated)}/日`
  }
  const baseLabel = option.standardDailyFee != null ? '标准床' : '当前日费'
  if (delta > 0) {
    return `加床日费 ${moneyText(estimated)}/日，比${baseLabel} ${moneyText(standard)}/日高 ${moneyText(delta)}/日`
  }
  if (delta < 0) {
    return `加床日费 ${moneyText(estimated)}/日，比${baseLabel} ${moneyText(standard)}/日低 ${moneyText(-delta)}/日`
  }
  return `加床日费 ${moneyText(estimated)}/日，与${baseLabel}同价`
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
  const transferRecommendation = ref<TransferRecommendation | null>(null)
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
      encounterApi.fetchEncounters({ status: 'PRE_ADMISSION', page: 1, size: encounterApi.PATIENT_LIST_PAGE_SIZE }),
      encounterApi.fetchEncounters({ status: 'IN_HOSPITAL', wardId, page: 1, size: encounterApi.PATIENT_LIST_PAGE_SIZE }),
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

  /** 在指定病区创建临时加床（调配加床可跨病区）；仅当目标为当前病区时刷新看板床位。 */
  async function createTempBedInWard(wardId: string, body: TemporaryBedBody, idempotencyKey?: string) {
    if (!wardId) {
      errorMessage.value = '请先选择病区'
      throw new Error(errorMessage.value)
    }
    saving.value = true
    errorMessage.value = ''
    lastErrorCode.value = null
    try {
      const created = await bedApi.createTemporaryBed(wardId, body, idempotencyKey ?? writeKey('tmp'))
      if (wardId === selectedWardId.value) {
        beds.value = await bedApi.fetchWardBeds(wardId)
        // 床位列表日费为房型标准价，临时床以创建响应定价为准回填展示。
        if (created.isAddedBed && created.dailyFee != null) {
          beds.value = beds.value.map((bed) =>
            bed.bedId === created.bedId ? { ...bed, dailyFee: created.dailyFee } : bed)
        }
      }
      return created
    } catch (error) {
      remember(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  async function createTempBed(body: TemporaryBedBody, idempotencyKey?: string) {
    return createTempBedInWard(selectedWardId.value, body, idempotencyKey)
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

  /** 获取在院患者调配建议（候选空床 + 可选加床病房 + 目标责任医生候选）。 */
  async function runTransferRecommend(
    encounterId: string,
    body: TransferRecommendationRequest = {},
    idempotencyKey?: string,
  ) {
    saving.value = true
    errorMessage.value = ''
    lastErrorCode.value = null
    try {
      const result = await bedApi.recommendTransfer(encounterId, body, idempotencyKey ?? writeKey('trc'))
      transferRecommendation.value = result
      return result
    } catch (error) {
      remember(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  /** 按调配建议确认调配（可带目标责任医生与推荐编号），成功后刷新床位与患者列表。 */
  async function confirmTransfer(encounterId: string, body: TransferEncounterBody, idempotencyKey?: string) {
    const moved = await transferBed(encounterId, body, idempotencyKey)
    transferRecommendation.value = null
    return moved
  }

  return {
    wards,
    selectedWardId,
    beds,
    encounters,
    recommendations,
    transferRecommendation,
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
    createTempBedInWard,
    transferBed,
    runTransferRecommend,
    confirmTransfer,
  }
}
