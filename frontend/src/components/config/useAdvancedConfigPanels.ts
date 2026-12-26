import { computed, onMounted, reactive, ref, watch } from 'vue'
import { safeMessage } from '@/composables/clinicalAsync'
import {
  parseJsonObjectText,
  parseJsonScopeText,
  useAdvancedConfig,
} from '@/composables/useAdvancedConfig'
import type {
  NurseZone,
  RagKnowledgeDoc,
  RagSkill,
  WardFloorLayout,
} from '@/api/advancedConfig'
import type { AdvancedConfigPanelsProps } from './advancedConfigPanelsContext'
import { fetchWardBeds as fetchBeds } from '@/api/beds'

export function useAdvancedConfigPanels(props: AdvancedConfigPanelsProps) {

const adv = useAdvancedConfig()

const selectedWardId = ref('')
const wardRoomOptions = ref<Array<{ value: string; label: string }>>([])
let roomOptionsSeq = 0
const floorCodeFilter = ref('')
const docSourceTypeFilter = ref('')
const docStatusFilter = ref('')

const floorDialogOpen = ref(false)
const floorViewOpen = ref(false)
const viewingFloor = ref<WardFloorLayout | null>(null)
const floorJsonError = ref('')
const floorForm = reactive({
  floorCode: '',
  layoutText: '{\n  "scale": 1,\n  "rooms": []\n}',
  active: true,
})

const zoneDialogOpen = ref(false)
const zoneForm = reactive({
  zoneId: '',
  zoneCode: '',
  zoneName: '',
  primaryNurseId: '',
  allowSoloHighRisk: false,
  status: 'ACTIVE',
  roomIds: [] as string[],
})

const docDialogOpen = ref(false)
const docForm = reactive({
  docId: '',
  docCode: '',
  docTitle: '',
  sourceType: 'GUIDELINE',
  version: '',
  abstractText: '',
  departmentScope: '',
  icdCodesText: '',
  riskTagsText: '',
  authorityScore: 0.8,
  ownerDept: '',
  fileId: '',
  chromaCollection: '',
  status: 'DRAFT',
})
// 适用科室多选 <-> 后端逗号分隔字符串
const departmentScopeList = computed<string[]>({
  get: () => docForm.departmentScope.split(',').map((item) => item.trim()).filter(Boolean),
  set: (value) => { docForm.departmentScope = value.join(',') },
})

const skillDialogOpen = ref(false)
const skillScopeError = ref('')
const skillForm = reactive({
  skillId: '',
  skillCode: '',
  skillName: '',
  abstractText: '',
  triggerKeywordsText: '',
  ragScopeText: '{\n  "sourceTypes": ["GUIDELINE"]\n}',
  topK: 5,
  minScore: null as number | null,
  status: 'ACTIVE',
})

const DOC_SOURCE_TYPES = ['GUIDELINE', 'DRUG_KB', 'QC_RULE']
const DOC_STATUSES = ['DRAFT', 'ACTIVE', 'DEPRECATED']
const SKILL_STATUSES = ['ACTIVE', 'DISABLED']
const ZONE_STATUSES = ['ACTIVE', 'INACTIVE']

onMounted(async () => {
  await initialize()
})

watch(() => props.mode, async () => {
  await initialize()
})

async function initialize() {
  try {
    await adv.loadWards()
    if (!selectedWardId.value) {
      selectedWardId.value = adv.wards.value[0]?.wardId ?? ''
    }
  } catch {
    // errorMessage 已由 useAdvancedConfig 写入。
  }
  if (selectedWardId.value) {
    await loadWardRoomOptions(selectedWardId.value)
  }
  await loadModeData()
}

async function loadWardRoomOptions(wardId: string): Promise<boolean> {
  const seq = ++roomOptionsSeq
  if (!wardId.trim() || selectedWardId.value !== wardId) {
    if (seq === roomOptionsSeq) {
      wardRoomOptions.value = []
    }
    return false
  }
  try {
    const beds = await fetchBeds(wardId)
    if (seq !== roomOptionsSeq || selectedWardId.value !== wardId) {
      return false
    }
    const roomMap = new Map<string, string>()
    for (const bed of Array.isArray(beds) ? beds : []) {
      const roomId = String(bed.roomId ?? '').trim()
      if (!roomId || roomMap.has(roomId)) {
        continue
      }
      const roomNo = bed.roomNo || roomId
      roomMap.set(roomId, `${roomNo}（编号 ${roomId}）`)
    }
    wardRoomOptions.value = [...roomMap.entries()].map(([value, label]) => ({ value, label }))
    return true
  } catch {
    if (seq === roomOptionsSeq && selectedWardId.value === wardId) {
      wardRoomOptions.value = []
      return true
    }
    return false
  }
}

async function loadModeData() {
  if (props.mode === 'floor' && selectedWardId.value) {
    await reloadFloorLayouts()
    return
  }
  if (props.mode === 'zone' && selectedWardId.value) {
    await reloadNurseZones()
    return
  }
  if (props.mode === 'rag') {
    await Promise.all([reloadRagDocs(), reloadRagSkills()])
  }
}

async function changeWard(wardId: string) {
  zoneDialogOpen.value = false
  selectedWardId.value = wardId
  await Promise.all([loadWardRoomOptions(wardId), loadModeData()])
}

async function reloadFloorLayouts() {
  if (!selectedWardId.value) {
    return
  }
  try {
    await adv.loadFloorLayouts(selectedWardId.value, floorCodeFilter.value.trim() || undefined)
  } catch {
    safeMessage('error', adv.errorMessage.value || '楼层布局加载失败')
  }
}

async function reloadNurseZones() {
  if (!selectedWardId.value) {
    return
  }
  try {
    await adv.loadNurseZones(selectedWardId.value)
  } catch {
    safeMessage('error', adv.errorMessage.value || '责任护士分区加载失败')
  }
}

async function reloadRagDocs() {
  try {
    await adv.loadRagDocs({
      sourceType: docSourceTypeFilter.value || undefined,
      status: docStatusFilter.value || undefined,
    })
  } catch {
    safeMessage('error', adv.errorMessage.value || 'RAG 知识文档加载失败')
  }
}

async function reloadRagSkills() {
  try {
    await adv.loadRagSkills()
  } catch {
    safeMessage('error', adv.errorMessage.value || 'RAG Skill 加载失败')
  }
}

function openFloorView(row: WardFloorLayout) {
  viewingFloor.value = row
  floorViewOpen.value = true
}

function openFloorCreate() {
  floorForm.floorCode = floorCodeFilter.value.trim()
  floorForm.layoutText = '{\n  "scale": 1,\n  "rooms": []\n}'
  floorForm.active = true
  floorJsonError.value = ''
  floorDialogOpen.value = true
}

function openFloorEdit(row: WardFloorLayout) {
  floorForm.floorCode = row.floorCode
  floorForm.layoutText = JSON.stringify(row.layout, null, 2)
  floorForm.active = true
  floorJsonError.value = ''
  floorDialogOpen.value = true
}

function formatFloorJson() {
  const parsed = parseJsonObjectText(floorForm.layoutText, '楼层布局')
  floorJsonError.value = parsed.error
  if (parsed.value) {
    floorForm.layoutText = JSON.stringify(parsed.value, null, 2)
  }
}

async function submitFloor() {
  if (!selectedWardId.value) {
    safeMessage('warning', '请先选择病区')
    return
  }
  const code = floorForm.floorCode.trim()
  if (!code || code.length > 16) {
    safeMessage('warning', '楼层编码不能为空且不超过 16 个字符')
    return
  }
  const parsed = parseJsonObjectText(floorForm.layoutText, '楼层布局')
  floorJsonError.value = parsed.error
  if (parsed.error || !parsed.value) {
    safeMessage('warning', parsed.error || '楼层布局不合法')
    return
  }
  try {
    await adv.saveFloorLayout(selectedWardId.value, code, {
      layout: parsed.value,
      active: floorForm.active,
    })
    floorDialogOpen.value = false
    safeMessage('success', '楼层布局新版本已保存')
    await reloadFloorLayouts()
  } catch {
    safeMessage('error', adv.errorMessage.value || '楼层布局保存失败')
  }
}

async function openZoneCreate() {
  zoneForm.zoneId = ''
  zoneForm.zoneCode = ''
  zoneForm.zoneName = ''
  zoneForm.primaryNurseId = ''
  zoneForm.allowSoloHighRisk = false
  zoneForm.status = 'ACTIVE'
  zoneForm.roomIds = []
  zoneDialogOpen.value = true
  await loadWardRoomOptions(selectedWardId.value)
}

async function openZoneEdit(row: NurseZone) {
  const editWardId = selectedWardId.value
  const editZoneId = row.zoneId
  zoneForm.zoneId = row.zoneId
  zoneForm.zoneCode = row.zoneCode
  zoneForm.zoneName = row.zoneName
  zoneForm.primaryNurseId = row.primaryNurseId ?? ''
  zoneForm.allowSoloHighRisk = row.allowSoloHighRisk
  zoneForm.status = row.status
  zoneForm.roomIds = (row.rooms ?? []).map((room) => String(room.roomId))
  zoneDialogOpen.value = true
  const latest = await loadWardRoomOptions(editWardId)
  if (!latest || selectedWardId.value !== editWardId) {
    return
  }
  if (!zoneDialogOpen.value || zoneForm.zoneId !== editZoneId) {
    return
  }
  const roomMap = new Map(wardRoomOptions.value.map((item) => [item.value, item.label]))
  for (const room of row.rooms ?? []) {
    const roomId = String(room.roomId ?? '').trim()
    if (!roomId) continue
    const roomNo = room.roomNo || roomId
    roomMap.set(roomId, room.roomNo ? `${roomNo}（编号 ${roomId}）` : (roomMap.get(roomId) ?? `${roomNo}（编号 ${roomId}）`))
  }
  wardRoomOptions.value = [...roomMap.entries()].map(([value, label]) => ({ value, label }))
}

function parseIdList(text: string): string[] {
  return text
    .split(/[,，\s]+/)
    .map((item) => item.trim())
    .filter(Boolean)
}

async function submitZone() {
  if (!selectedWardId.value) {
    safeMessage('warning', '请先选择病区')
    return
  }
  if (!zoneForm.zoneCode.trim() || !zoneForm.zoneName.trim()) {
    safeMessage('warning', '请填写分区编码与名称')
    return
  }
  if (zoneForm.roomIds.length === 0) {
    safeMessage('warning', '请至少选择一个所辖病房')
    return
  }
  const payload = {
    zoneCode: zoneForm.zoneCode.trim(),
    zoneName: zoneForm.zoneName.trim(),
    primaryNurseId: zoneForm.primaryNurseId.trim() || null,
    allowSoloHighRisk: zoneForm.allowSoloHighRisk,
    status: zoneForm.status,
    roomIds: [...zoneForm.roomIds],
  }
  try {
    if (zoneForm.zoneId) {
      await adv.updateNurseZone(zoneForm.zoneId, payload)
      safeMessage('success', '责任护士分区已更新')
    } else {
      await adv.createNurseZone(selectedWardId.value, payload)
      safeMessage('success', '责任护士分区已创建')
    }
    zoneDialogOpen.value = false
  } catch {
    safeMessage('error', adv.errorMessage.value || '责任护士分区保存失败')
  }
}

function openDocCreate() {
  docForm.docId = ''
  docForm.docCode = ''
  docForm.docTitle = ''
  docForm.sourceType = docSourceTypeFilter.value || 'GUIDELINE'
  docForm.version = ''
  docForm.abstractText = ''
  docForm.departmentScope = ''
  docForm.icdCodesText = ''
  docForm.riskTagsText = ''
  docForm.authorityScore = 0.8
  docForm.ownerDept = ''
  docForm.fileId = ''
  docForm.chromaCollection = ''
  docForm.status = 'DRAFT'
  docDialogOpen.value = true
}

function openDocEdit(row: RagKnowledgeDoc) {
  docForm.docId = row.docId
  docForm.docCode = row.docCode
  docForm.docTitle = row.docTitle
  docForm.sourceType = row.sourceType
  docForm.version = row.version
  docForm.abstractText = row.abstractText
  docForm.departmentScope = row.departmentScope ?? ''
  docForm.icdCodesText = (row.icdCodes ?? []).join(', ')
  docForm.riskTagsText = (row.riskTags ?? []).join(', ')
  docForm.authorityScore = Number(row.authorityScore)
  docForm.ownerDept = row.ownerDept
  docForm.fileId = row.fileId ?? ''
  docForm.chromaCollection = row.chromaCollection ?? ''
  docForm.status = row.status
  docDialogOpen.value = true
}

async function submitDoc() {
  if (!docForm.docCode.trim() || !docForm.docTitle.trim() || !docForm.version.trim()
    || !docForm.abstractText.trim() || !docForm.ownerDept.trim()) {
    safeMessage('warning', '请补全文档编码、标题、版本、摘要与维护科室')
    return
  }
  const fileId = docForm.fileId.trim()
  if (fileId && !/^[1-9]\d*$/.test(fileId)) {
    safeMessage('warning', '受控文件 ID 必须为正整数')
    return
  }
  const payload = {
    docCode: docForm.docCode.trim(),
    docTitle: docForm.docTitle.trim(),
    sourceType: docForm.sourceType,
    version: docForm.version.trim(),
    abstractText: docForm.abstractText.trim(),
    departmentScope: docForm.departmentScope.trim() || null,
    icdCodes: parseIdList(docForm.icdCodesText),
    riskTags: parseIdList(docForm.riskTagsText),
    authorityScore: Number(docForm.authorityScore),
    ownerDept: docForm.ownerDept.trim(),
    fileId: fileId || null,
    chromaCollection: docForm.chromaCollection.trim() || null,
    status: docForm.status,
  }
  try {
    if (docForm.docId) {
      await adv.updateRagDoc(docForm.docId, payload)
      safeMessage('success', 'RAG 知识文档已更新')
    } else {
      await adv.createRagDoc(payload)
      safeMessage('success', 'RAG 知识文档已创建')
    }
    docDialogOpen.value = false
    await reloadRagDocs()
  } catch {
    safeMessage('error', adv.errorMessage.value || 'RAG 知识文档保存失败')
  }
}

function openSkillCreate() {
  skillForm.skillId = ''
  skillForm.skillCode = ''
  skillForm.skillName = ''
  skillForm.abstractText = ''
  skillForm.triggerKeywordsText = ''
  skillForm.ragScopeText = '{\n  "sourceTypes": ["GUIDELINE"]\n}'
  skillForm.topK = 5
  skillForm.minScore = null
  skillForm.status = 'ACTIVE'
  skillScopeError.value = ''
  skillDialogOpen.value = true
}

function openSkillEdit(row: RagSkill) {
  skillForm.skillId = row.skillId
  skillForm.skillCode = row.skillCode
  skillForm.skillName = row.skillName
  skillForm.abstractText = row.abstractText
  skillForm.triggerKeywordsText = (row.triggerKeywords ?? []).join(', ')
  skillForm.ragScopeText = JSON.stringify(row.ragScope ?? {}, null, 2)
  skillForm.topK = row.topK
  skillForm.minScore = row.minScore == null ? null : Number(row.minScore)
  skillForm.status = row.status
  skillScopeError.value = ''
  skillDialogOpen.value = true
}

function formatSkillScope() {
  const parsed = parseJsonScopeText(skillForm.ragScopeText, '检索范围')
  skillScopeError.value = parsed.error
  if (parsed.value) {
    skillForm.ragScopeText = JSON.stringify(parsed.value, null, 2)
  }
}

async function submitSkill() {
  if (!skillForm.skillCode.trim() || !skillForm.skillName.trim() || !skillForm.abstractText.trim()) {
    safeMessage('warning', '请填写 Skill 编码、名称与摘要')
    return
  }
  const keywords = parseIdList(skillForm.triggerKeywordsText)
  if (keywords.length === 0) {
    safeMessage('warning', '触发关键词至少填写 1 个')
    return
  }
  const parsedScope = parseJsonScopeText(skillForm.ragScopeText, '检索范围')
  skillScopeError.value = parsedScope.error
  if (parsedScope.error || !parsedScope.value) {
    safeMessage('warning', parsedScope.error || '检索范围不合法')
    return
  }
  if (typeof skillForm.topK !== 'number' || !Number.isInteger(skillForm.topK)
    || skillForm.topK < 1 || skillForm.topK > 50) {
    safeMessage('warning', '召回条数必须为 1～50 的整数')
    return
  }
  const payload = {
    skillCode: skillForm.skillCode.trim(),
    skillName: skillForm.skillName.trim(),
    abstractText: skillForm.abstractText.trim(),
    triggerKeywords: keywords,
    ragScope: parsedScope.value,
    topK: skillForm.topK,
    minScore: skillForm.minScore == null ? null : Number(skillForm.minScore),
    status: skillForm.status,
  }
  try {
    if (skillForm.skillId) {
      await adv.updateRagSkill(skillForm.skillId, payload)
      safeMessage('success', 'RAG Skill 已更新')
    } else {
      await adv.createRagSkill(payload)
      safeMessage('success', 'RAG Skill 已创建')
    }
    skillDialogOpen.value = false
  } catch {
    safeMessage('error', adv.errorMessage.value || 'RAG Skill 保存失败')
  }
}

function prettyJson(value: unknown): string {
  return JSON.stringify(value ?? {}, null, 2)
}

  return { adv, selectedWardId, wardRoomOptions, floorCodeFilter, docSourceTypeFilter, docStatusFilter, floorDialogOpen, floorViewOpen, viewingFloor, floorJsonError, floorForm, zoneDialogOpen, zoneForm, docDialogOpen, docForm, departmentScopeList, skillDialogOpen, skillScopeError, skillForm, DOC_SOURCE_TYPES, DOC_STATUSES, SKILL_STATUSES, ZONE_STATUSES, initialize, loadModeData, loadWardRoomOptions, changeWard, reloadFloorLayouts, reloadNurseZones, reloadRagDocs, reloadRagSkills, openFloorView, openFloorCreate, openFloorEdit, formatFloorJson, submitFloor, openZoneCreate, openZoneEdit, parseIdList, submitZone, openDocCreate, openDocEdit, submitDoc, openSkillCreate, openSkillEdit, formatSkillScope, submitSkill, prettyJson }
}
