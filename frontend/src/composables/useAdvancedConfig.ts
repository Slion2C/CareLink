import { getCurrentInstance, onUnmounted, ref } from 'vue'
import { ApiError } from '../api/client'
import * as configApi from '../api/config'
import * as advancedConfigApi from '../api/advancedConfig'
import type { Ward } from '../api/config'
import type {
  JsonScope,
  NurseZone,
  NurseZoneRequest,
  RagDocFilter,
  RagKnowledgeDoc,
  RagKnowledgeDocRequest,
  RagSkill,
  RagSkillRequest,
  WardFloorLayout,
  WardFloorLayoutRequest,
} from '../api/advancedConfig'
import {
  asyncScopeAllows,
  createAsyncScope,
  disposeAsyncScope,
  nextAsyncToken,
} from './clinicalAsync'
import { emptyWriteKey, resetWriteKey, stableWriteKey, type WriteKeyBag } from '../utils/stableWriteKey'

export interface ParsedJson<T> {
  value: T | null
  error: string
}

/** 楼层布局 JSON 必须是含至少一个键的普通对象。 */
export function parseJsonObjectText(
  text: string,
  label = 'JSON 对象',
): ParsedJson<Record<string, unknown>> {
  const trimmed = text.trim()
  if (!trimmed) {
    return { value: null, error: `${label}不能为空` }
  }
  try {
    const parsed = JSON.parse(trimmed) as unknown
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return { value: null, error: `${label}必须是 JSON 对象` }
    }
    if (Object.keys(parsed).length === 0) {
      return { value: null, error: `${label}不能是空对象` }
    }
    return { value: parsed as Record<string, unknown>, error: '' }
  } catch {
    return { value: null, error: `${label}不是合法 JSON` }
  }
}

/** RAG Skill 范围必须是含至少一个元素/键的 JSON 数组或对象。 */
export function parseJsonScopeText(text: string, label = 'ragScope'): ParsedJson<JsonScope> {
  const trimmed = text.trim()
  if (!trimmed) {
    return { value: null, error: `${label}不能为空` }
  }
  try {
    const parsed = JSON.parse(trimmed) as unknown
    if (Array.isArray(parsed)) {
      if (parsed.length === 0) {
        return { value: null, error: `${label}数组不能为空` }
      }
      return { value: parsed as unknown[], error: '' }
    }
    if (!parsed || typeof parsed !== 'object') {
      return { value: null, error: `${label}必须是 JSON 数组或对象` }
    }
    if (Object.keys(parsed).length === 0) {
      return { value: null, error: `${label}不能是空对象` }
    }
    return { value: parsed as Record<string, unknown>, error: '' }
  } catch {
    return { value: null, error: `${label}不是合法 JSON` }
  }
}

function messageOf(error: unknown, fallback: string): string {
  if (error instanceof ApiError && error.message) {
    return error.message
  }
  if (error instanceof Error && error.message) {
    return error.message
  }
  return fallback
}

function isNonEmptyObject(value: unknown): value is Record<string, unknown> {
  return Boolean(value) && typeof value === 'object' && !Array.isArray(value)
    && Object.keys(value as Record<string, unknown>).length > 0
}

function isNonEmptyScope(value: unknown): value is JsonScope {
  if (Array.isArray(value)) {
    return value.length > 0
  }
  return isNonEmptyObject(value)
}

export function useAdvancedConfig() {
  const floorLayouts = ref<WardFloorLayout[]>([])
  const nurseZones = ref<NurseZone[]>([])
  const ragDocs = ref<RagKnowledgeDoc[]>([])
  const ragSkills = ref<RagSkill[]>([])
  const wards = ref<Ward[]>([])
  const loading = ref(false)
  const saving = ref(false)
  const errorMessage = ref('')

  const lifecycle = createAsyncScope()
  const floorScope = createAsyncScope()
  const zoneScope = createAsyncScope()
  const docScope = createAsyncScope()
  const skillScope = createAsyncScope()
  let floorContext = ''
  let zoneContext = ''
  let docContext = ''
  let activeLoads = 0

  const floorBag: WriteKeyBag = emptyWriteKey()
  const createZoneBag: WriteKeyBag = emptyWriteKey()
  const updateZoneBag: WriteKeyBag = emptyWriteKey()
  const createDocBag: WriteKeyBag = emptyWriteKey()
  const updateDocBag: WriteKeyBag = emptyWriteKey()
  const createSkillBag: WriteKeyBag = emptyWriteKey()
  const updateSkillBag: WriteKeyBag = emptyWriteKey()

  if (getCurrentInstance()) {
    onUnmounted(() => dispose())
  }

  function dispose() {
    disposeAsyncScope(lifecycle)
    disposeAsyncScope(floorScope)
    disposeAsyncScope(zoneScope)
    disposeAsyncScope(docScope)
    disposeAsyncScope(skillScope)
    activeLoads = 0
    loading.value = false
    saving.value = false
  }

  function beginLoad() {
    activeLoads += 1
    loading.value = true
  }

  function endLoad() {
    activeLoads = Math.max(0, activeLoads - 1)
    loading.value = activeLoads > 0
  }

  async function loadWards(): Promise<Ward[]> {
    try {
      const rows = await configApi.fetchWards({ status: 'ACTIVE' })
      if (!lifecycle.disposed) {
        wards.value = rows
      }
      return rows
    } catch (error) {
      if (!lifecycle.disposed) {
        errorMessage.value = messageOf(error, '病区列表加载失败')
      }
      throw error
    }
  }

  async function loadFloorLayouts(wardId: string, floorCode?: string): Promise<void> {
    const context = `${wardId}|${floorCode ?? ''}`
    floorContext = context
    const token = nextAsyncToken(floorScope)
    beginLoad()
    errorMessage.value = ''
    try {
      const rows = await advancedConfigApi.listFloorLayouts(wardId, floorCode || undefined)
      if (!asyncScopeAllows(floorScope, token, floorContext === context)) {
        return
      }
      floorLayouts.value = rows
    } catch (error) {
      if (!asyncScopeAllows(floorScope, token, floorContext === context)) {
        return
      }
      floorLayouts.value = []
      errorMessage.value = messageOf(error, '楼层布局加载失败')
      throw error
    } finally {
      endLoad()
    }
  }

  async function loadNurseZones(wardId: string): Promise<void> {
    zoneContext = wardId
    const token = nextAsyncToken(zoneScope)
    beginLoad()
    errorMessage.value = ''
    try {
      const rows = await advancedConfigApi.listNurseZones(wardId)
      if (!asyncScopeAllows(zoneScope, token, zoneContext === wardId)) {
        return
      }
      nurseZones.value = rows
    } catch (error) {
      if (!asyncScopeAllows(zoneScope, token, zoneContext === wardId)) {
        return
      }
      nurseZones.value = []
      errorMessage.value = messageOf(error, '责任护士分区加载失败')
      throw error
    } finally {
      endLoad()
    }
  }

  async function loadRagDocs(filter?: RagDocFilter): Promise<void> {
    const context = `${filter?.sourceType ?? ''}|${filter?.status ?? ''}`
    docContext = context
    const token = nextAsyncToken(docScope)
    beginLoad()
    errorMessage.value = ''
    try {
      const rows = await advancedConfigApi.listRagDocs(filter)
      if (!asyncScopeAllows(docScope, token, docContext === context)) {
        return
      }
      ragDocs.value = rows
    } catch (error) {
      if (!asyncScopeAllows(docScope, token, docContext === context)) {
        return
      }
      ragDocs.value = []
      errorMessage.value = messageOf(error, 'RAG 知识文档加载失败')
      throw error
    } finally {
      endLoad()
    }
  }

  async function loadRagSkills(): Promise<void> {
    const token = nextAsyncToken(skillScope)
    beginLoad()
    errorMessage.value = ''
    try {
      const rows = await advancedConfigApi.listRagSkills()
      if (!asyncScopeAllows(skillScope, token, true)) {
        return
      }
      ragSkills.value = rows
    } catch (error) {
      if (!asyncScopeAllows(skillScope, token, true)) {
        return
      }
      ragSkills.value = []
      errorMessage.value = messageOf(error, 'RAG Skill 加载失败')
      throw error
    } finally {
      endLoad()
    }
  }

  async function persistWrite<T>(
    bag: WriteKeyBag,
    action: () => Promise<T>,
    apply: (saved: T) => void,
    isStillCurrent: () => boolean,
  ): Promise<T> {
    saving.value = true
    errorMessage.value = ''
    try {
      const saved = await action()
      resetWriteKey(bag)
      if (!lifecycle.disposed && isStillCurrent()) {
        apply(saved)
      }
      return saved
    } catch (error) {
      if (!lifecycle.disposed && isStillCurrent()) {
        errorMessage.value = messageOf(error, '保存失败')
      }
      throw error
    } finally {
      saving.value = false
    }
  }

  async function saveFloorLayout(
    wardId: string,
    floorCode: string,
    payload: WardFloorLayoutRequest,
  ): Promise<WardFloorLayout> {
    if (!isNonEmptyObject(payload.layout)) {
      errorMessage.value = '楼层布局必须是含至少一个字段的 JSON 对象'
      throw new Error(errorMessage.value)
    }
    if (typeof payload.active !== 'boolean') {
      errorMessage.value = '请指定是否激活该布局版本'
      throw new Error(errorMessage.value)
    }
    const key = stableWriteKey(floorBag, {
      wardId,
      floorCode,
      layout: payload.layout,
      active: payload.active,
    })
    const startContext = floorContext
    const startSeq = floorScope.seq
    return persistWrite(
      floorBag,
      () => advancedConfigApi.saveFloorLayout(wardId, floorCode, payload, key),
      (saved) => {
        if (saved.active) {
          floorLayouts.value = floorLayouts.value.map((item) =>
            item.wardId === saved.wardId && item.floorCode === saved.floorCode
              ? { ...item, active: false }
              : item,
          )
        }
        floorLayouts.value = [
          saved,
          ...floorLayouts.value.filter((item) => item.layoutId !== saved.layoutId),
        ]
      },
      () => floorContext === startContext && floorScope.seq === startSeq,
    )
  }

  async function createNurseZone(wardId: string, payload: NurseZoneRequest): Promise<NurseZone> {
    validateZonePayload(payload)
    const key = stableWriteKey(createZoneBag, { wardId, ...payload })
    const startContext = zoneContext
    const startSeq = zoneScope.seq
    return persistWrite(
      createZoneBag,
      () => advancedConfigApi.createNurseZone(wardId, payload, key),
      (saved) => {
        nurseZones.value = [
          ...nurseZones.value.filter((item) => item.zoneId !== saved.zoneId),
          saved,
        ]
      },
      () => zoneContext === startContext && zoneScope.seq === startSeq,
    )
  }

  async function updateNurseZone(zoneId: string, payload: NurseZoneRequest): Promise<NurseZone> {
    validateZonePayload(payload)
    const key = stableWriteKey(updateZoneBag, { zoneId, ...payload })
    const startContext = zoneContext
    const startSeq = zoneScope.seq
    return persistWrite(
      updateZoneBag,
      () => advancedConfigApi.updateNurseZone(zoneId, payload, key),
      (saved) => {
        nurseZones.value = [
          ...nurseZones.value.filter((item) => item.zoneId !== saved.zoneId),
          saved,
        ]
      },
      () => zoneContext === startContext && zoneScope.seq === startSeq,
    )
  }

  async function createRagDoc(payload: RagKnowledgeDocRequest): Promise<RagKnowledgeDoc> {
    validateDocPayload(payload)
    const key = stableWriteKey(createDocBag, payload)
    const startContext = docContext
    const startSeq = docScope.seq
    return persistWrite(
      createDocBag,
      () => advancedConfigApi.createRagDoc(payload, key),
      (saved) => {
        ragDocs.value = [saved, ...ragDocs.value.filter((item) => item.docId !== saved.docId)]
      },
      () => docContext === startContext && docScope.seq === startSeq,
    )
  }

  async function updateRagDoc(docId: string, payload: RagKnowledgeDocRequest): Promise<RagKnowledgeDoc> {
    validateDocPayload(payload)
    const key = stableWriteKey(updateDocBag, { docId, ...payload })
    const startContext = docContext
    const startSeq = docScope.seq
    return persistWrite(
      updateDocBag,
      () => advancedConfigApi.updateRagDoc(docId, payload, key),
      (saved) => {
        const index = ragDocs.value.findIndex((item) => item.docId === saved.docId)
        if (index >= 0) {
          ragDocs.value.splice(index, 1, saved)
        } else {
          ragDocs.value = [saved, ...ragDocs.value]
        }
      },
      () => docContext === startContext && docScope.seq === startSeq,
    )
  }

  async function createRagSkill(payload: RagSkillRequest): Promise<RagSkill> {
    validateSkillPayload(payload)
    const key = stableWriteKey(createSkillBag, payload)
    const startSeq = skillScope.seq
    return persistWrite(
      createSkillBag,
      () => advancedConfigApi.createRagSkill(payload, key),
      (saved) => {
        ragSkills.value = [
          ...ragSkills.value.filter((item) => item.skillId !== saved.skillId),
          saved,
        ]
      },
      () => skillScope.seq === startSeq,
    )
  }

  async function updateRagSkill(skillId: string, payload: RagSkillRequest): Promise<RagSkill> {
    validateSkillPayload(payload)
    const key = stableWriteKey(updateSkillBag, { skillId, ...payload })
    const startSeq = skillScope.seq
    return persistWrite(
      updateSkillBag,
      () => advancedConfigApi.updateRagSkill(skillId, payload, key),
      (saved) => {
        const index = ragSkills.value.findIndex((item) => item.skillId === saved.skillId)
        if (index >= 0) {
          ragSkills.value.splice(index, 1, saved)
        } else {
          ragSkills.value = [...ragSkills.value, saved]
        }
      },
      () => skillScope.seq === startSeq,
    )
  }

  function validateZonePayload(payload: NurseZoneRequest) {
    if (!payload.zoneCode?.trim() || !payload.zoneName?.trim()) {
      errorMessage.value = '分区编码与名称不能为空'
      throw new Error(errorMessage.value)
    }
    if (!Array.isArray(payload.roomIds) || payload.roomIds.some((id) => !/^[1-9]\d*$/.test(String(id).trim()))) {
      errorMessage.value = '所辖病房 ID 必须为正整数列表'
      throw new Error(errorMessage.value)
    }
  }

  function validateDocPayload(payload: RagKnowledgeDocRequest) {
    if (!payload.docCode?.trim() || !payload.docTitle?.trim() || !payload.version?.trim()
      || !payload.abstractText?.trim() || !payload.ownerDept?.trim()) {
      errorMessage.value = '文档编码、标题、版本、摘要与维护科室不能为空'
      throw new Error(errorMessage.value)
    }
    if (!['GUIDELINE', 'DRUG_KB', 'QC_RULE'].includes(payload.sourceType)) {
      errorMessage.value = '文档来源必须是 GUIDELINE、DRUG_KB 或 QC_RULE'
      throw new Error(errorMessage.value)
    }
    if (!['DRAFT', 'ACTIVE', 'DEPRECATED'].includes(payload.status)) {
      errorMessage.value = '文档状态必须是 DRAFT、ACTIVE 或 DEPRECATED'
      throw new Error(errorMessage.value)
    }
    if (typeof payload.authorityScore !== 'number' || Number.isNaN(payload.authorityScore)
      || payload.authorityScore < 0 || payload.authorityScore > 1) {
      errorMessage.value = '权威分值必须在 0～1 之间'
      throw new Error(errorMessage.value)
    }
    if (payload.fileId != null && payload.fileId !== '' && !/^[1-9]\d*$/.test(payload.fileId.trim())) {
      errorMessage.value = '受控文件 ID 必须为正整数'
      throw new Error(errorMessage.value)
    }
  }

  function validateSkillPayload(payload: RagSkillRequest) {
    const keywords = (payload.triggerKeywords ?? []).map((item) => item.trim()).filter(Boolean)
    if (!payload.skillCode?.trim() || !payload.skillName?.trim() || !payload.abstractText?.trim()) {
      errorMessage.value = 'Skill 编码、名称与摘要不能为空'
      throw new Error(errorMessage.value)
    }
    if (keywords.length === 0) {
      errorMessage.value = '触发关键词至少填写 1 个'
      throw new Error(errorMessage.value)
    }
    if (!isNonEmptyScope(payload.ragScope)) {
      errorMessage.value = '检索范围必须是含内容的 JSON 数组或对象'
      throw new Error(errorMessage.value)
    }
    if (payload.topK != null && (!Number.isInteger(payload.topK) || payload.topK < 1 || payload.topK > 50)) {
      errorMessage.value = 'topK 必须为 1～50 的整数'
      throw new Error(errorMessage.value)
    }
    if (payload.minScore != null && (typeof payload.minScore !== 'number' || Number.isNaN(payload.minScore)
      || payload.minScore < 0 || payload.minScore > 1)) {
      errorMessage.value = 'minScore 必须在 0～1 之间'
      throw new Error(errorMessage.value)
    }
    if (!['ACTIVE', 'DISABLED'].includes(payload.status)) {
      errorMessage.value = 'Skill 状态必须是 ACTIVE 或 DISABLED'
      throw new Error(errorMessage.value)
    }
  }

  return {
    floorLayouts,
    nurseZones,
    ragDocs,
    ragSkills,
    wards,
    loading,
    saving,
    errorMessage,
    loadWards,
    loadFloorLayouts,
    saveFloorLayout,
    loadNurseZones,
    createNurseZone,
    updateNurseZone,
    loadRagDocs,
    createRagDoc,
    updateRagDoc,
    loadRagSkills,
    createRagSkill,
    updateRagSkill,
    dispose,
  }
}
