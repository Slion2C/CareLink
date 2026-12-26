import { ref } from 'vue'
import * as configApi from '../api/config'
import { toUserErrorMessage } from '../utils/userErrorMessage'
import { getActiveClinicalCache } from '../stores/clinicalCache'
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
      const cache = getActiveClinicalCache()
      const [types, levels, wardRows, templates, pathways] = cache
        ? await Promise.all([
            cache.getRoomTypes({ force: true }),
            cache.getCareLevels({ force: true }),
            cache.getWards({ force: true }),
            cache.getEmrTemplates({ force: true }),
            cache.getClinicalPathways({ force: true }),
          ])
        : await Promise.all([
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
      errorMessage.value = toUserErrorMessage(error, '配置加载失败')
      throw error
    } finally {
      loading.value = false
    }
  }

  async function saveRoomType(body: RoomTypeWrite & { roomTypeId?: string }, idempotencyKey?: string) {
    const result = await persist(async () => {
      if (body.roomTypeId) {
        const { roomTypeId, ...payload } = body
        return configApi.updateRoomType(roomTypeId, payload, idempotencyKey)
      }
      return configApi.createRoomType(body, idempotencyKey)
    })
    getActiveClinicalCache()?.invalidate('roomTypes')
    return result
  }

  async function saveCareLevel(body: CareLevelWrite & { careLevelId?: string }, idempotencyKey?: string) {
    const result = await persist(async () => {
      if (body.careLevelId) {
        const { careLevelId, ...payload } = body
        return configApi.updateCareLevel(careLevelId, payload, idempotencyKey)
      }
      return configApi.createCareLevel(body, idempotencyKey)
    })
    getActiveClinicalCache()?.invalidate('careLevels')
    return result
  }

  async function saveWard(body: WardWrite & { wardId?: string }, idempotencyKey?: string) {
    const result = await persist(async () => {
      if (body.wardId) {
        const { wardId, ...payload } = body
        return configApi.updateWard(wardId, payload, idempotencyKey)
      }
      return configApi.createWard(body, idempotencyKey)
    })
    getActiveClinicalCache()?.invalidate('wards')
    return result
  }

  async function loadWardBeds(wardId: string): Promise<BedResource[]> {
    try {
      return await configApi.fetchWardBeds(wardId)
    } catch (error) {
      errorMessage.value = toUserErrorMessage(error, '床位加载失败')
      throw error
    }
  }

  async function saveWardLayout(wardId: string, rooms: RoomLayout[], idempotencyKey?: string): Promise<WardLayout> {
    return persist(() => configApi.saveWardLayout(wardId, { rooms }, idempotencyKey))
  }

  async function saveEmrTemplate(body: EmrTemplateWrite & { templateId?: string }, idempotencyKey?: string) {
    const result = await persist(async () => {
      if (body.templateId) {
        const { templateId, ...payload } = body
        return configApi.updateEmrTemplate(templateId, payload, idempotencyKey)
      }
      return configApi.createEmrTemplate(body, idempotencyKey)
    })
    getActiveClinicalCache()?.invalidate('emrTemplates')
    return result
  }

  async function saveClinicalPathway(body: ClinicalPathwayWrite & { pathwayId?: string }, idempotencyKey?: string) {
    const result = await persist(async () => {
      if (body.pathwayId) {
        const { pathwayId, ...payload } = body
        return configApi.updateClinicalPathway(pathwayId, payload, idempotencyKey)
      }
      return configApi.createClinicalPathway(body, idempotencyKey)
    })
    getActiveClinicalCache()?.invalidate('clinicalPathways')
    return result
  }

  async function persist<T>(action: () => Promise<T>): Promise<T> {
    saving.value = true
    errorMessage.value = ''
    try {
      return await action()
    } catch (error) {
      errorMessage.value = toUserErrorMessage(error, '保存失败')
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
