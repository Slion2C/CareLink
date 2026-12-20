import { ref } from 'vue'
import { ApiError } from '../api/client'
import * as configApi from '../api/config'
import type {
  BedResource,
  CareLevel,
  CareLevelWrite,
  ClinicalPathway,
  ClinicalPathwayWrite,
  EmrTemplate,
  EmrTemplateWrite,
  RoomLayout,
  RoomType,
  RoomTypeWrite,
  Ward,
  WardLayout,
  WardWrite,
} from '../api/config'

export function useConfig() {
  const roomTypes = ref<RoomType[]>([])
  const careLevels = ref<CareLevel[]>([])
  const wards = ref<Ward[]>([])
  const emrTemplates = ref<EmrTemplate[]>([])
  const clinicalPathways = ref<ClinicalPathway[]>([])
  const loading = ref(false)
  const saving = ref(false)
  const errorMessage = ref('')

  async function loadAll() {
    loading.value = true
    errorMessage.value = ''
    try {
      const [types, levels, wardRows, templates, pathways] = await Promise.all([
        configApi.fetchRoomTypes(),
        configApi.fetchCareLevels(),
        configApi.fetchWards(),
        configApi.fetchEmrTemplates(),
        configApi.fetchClinicalPathways(),
      ])
      roomTypes.value = types
      careLevels.value = levels
      wards.value = wardRows
      emrTemplates.value = templates
      clinicalPathways.value = pathways
    } catch (error) {
      errorMessage.value = messageOf(error, '配置加载失败')
      throw error
    } finally {
      loading.value = false
    }
  }

  async function saveRoomType(body: RoomTypeWrite & { roomTypeId?: string }, idempotencyKey?: string) {
    return persist(async () => {
      if (body.roomTypeId) {
        const { roomTypeId, ...payload } = body
        return configApi.updateRoomType(roomTypeId, payload, idempotencyKey)
      }
      return configApi.createRoomType(body, idempotencyKey)
    })
  }

  async function saveCareLevel(body: CareLevelWrite & { careLevelId?: string }, idempotencyKey?: string) {
    return persist(async () => {
      if (body.careLevelId) {
        const { careLevelId, ...payload } = body
        return configApi.updateCareLevel(careLevelId, payload, idempotencyKey)
      }
      return configApi.createCareLevel(body, idempotencyKey)
    })
  }

  async function saveWard(body: WardWrite & { wardId?: string }, idempotencyKey?: string) {
    return persist(async () => {
      if (body.wardId) {
        const { wardId, ...payload } = body
        return configApi.updateWard(wardId, payload, idempotencyKey)
      }
      return configApi.createWard(body, idempotencyKey)
    })
  }

  async function loadWardBeds(wardId: string): Promise<BedResource[]> {
    try {
      return await configApi.fetchWardBeds(wardId)
    } catch (error) {
      errorMessage.value = messageOf(error, '床位加载失败')
      throw error
    }
  }

  async function saveWardLayout(wardId: string, rooms: RoomLayout[], idempotencyKey?: string): Promise<WardLayout> {
    return persist(() => configApi.saveWardLayout(wardId, { rooms }, idempotencyKey))
  }

  async function saveEmrTemplate(body: EmrTemplateWrite & { templateId?: string }, idempotencyKey?: string) {
    return persist(async () => {
      if (body.templateId) {
        const { templateId, ...payload } = body
        return configApi.updateEmrTemplate(templateId, payload, idempotencyKey)
      }
      return configApi.createEmrTemplate(body, idempotencyKey)
    })
  }

  async function saveClinicalPathway(body: ClinicalPathwayWrite & { pathwayId?: string }, idempotencyKey?: string) {
    return persist(async () => {
      if (body.pathwayId) {
        const { pathwayId, ...payload } = body
        return configApi.updateClinicalPathway(pathwayId, payload, idempotencyKey)
      }
      return configApi.createClinicalPathway(body, idempotencyKey)
    })
  }

  async function persist<T>(action: () => Promise<T>): Promise<T> {
    saving.value = true
    errorMessage.value = ''
    try {
      return await action()
    } catch (error) {
      errorMessage.value = messageOf(error, '保存失败')
      throw error
    } finally {
      saving.value = false
    }
  }

  return {
    roomTypes,
    careLevels,
    wards,
    emrTemplates,
    clinicalPathways,
    loading,
    saving,
    errorMessage,
    loadAll,
    saveRoomType,
    saveCareLevel,
    saveWard,
    loadWardBeds,
    saveWardLayout,
    saveEmrTemplate,
    saveClinicalPathway,
  }
}

function messageOf(error: unknown, fallback: string): string {
  if (error instanceof ApiError && error.message) {
    return error.message
  }
  return fallback
}
