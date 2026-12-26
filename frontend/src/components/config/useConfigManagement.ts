import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { bedStatusLabel, labelOf, nameWithId, pathwayItemCategoryLabel } from '@/utils/labels'
import type { BedInfo } from '@/components/CanvasBedMap.vue'
import { useConfig } from '@/composables/useConfig'
import type { BedResource, PathwayItem, RoomLayout, WardLayout } from '@/api/config'
import { buildPathwayPayload } from '@/utils/pathwayPayload'
import { DEPARTMENT_OPTIONS } from '@/utils/clinicalDictionaries'

export function useConfigManagement() {
const RECORD_TYPES = ['ADMISSION', 'FIRST_COURSE', 'WARD_ROUND', 'DAILY_COURSE', 'RESCUE', 'OPERATION', 'DISCHARGE', 'SUMMARY', 'OUTPATIENT_INITIAL', 'OUTPATIENT_FOLLOWUP', 'EMERGENCY_NOTE']
const TEMPLATE_STATUS = ['DRAFT', 'ACTIVE', 'DISABLED']
const ACTIVE_STATUS = ['ACTIVE', 'INACTIVE']
const PATHWAY_STATUS = ['DRAFT', 'ACTIVE', 'INACTIVE']
const ITEM_CATEGORIES = ['ORDER', 'LAB', 'EXAM', 'NURSING', 'MONITORING', 'EDUCATION', 'DISCHARGE_CRITERIA']
const GENDER = ['MIXED', 'MALE', 'FEMALE']
const ISOLATION = ['NONE', 'CONTACT', 'DROPLET', 'AIRBORNE']
const BED_TYPES = ['STANDARD', 'TEMPORARY', 'ICU']
const BED_STATUS = ['AVAILABLE', 'MAINTENANCE', 'DISABLED']

const cfg = useConfig()

const roomOpen = ref(false)
const careOpen = ref(false)
const wardOpen = ref(false)
const templateOpen = ref(false)
const pathwayOpen = ref(false)
const layoutOpen = ref(false)
const schemaError = ref('')
const contentError = ref('')
const layoutNeedsReview = ref(false)
const layoutCache = new Map<string, WardLayout>()

const roomForm = reactive(blankRoom())
const careForm = reactive(blankCare())
const wardForm = reactive(blankWard())
const templateForm = reactive(blankTemplate())
const pathwayForm = reactive(blankPathway())
const layoutForm = reactive({
  wardId: '',
  rooms: [] as LayoutRoom[],
})

const roomKey = keyBag()
const careKey = keyBag()
const wardKey = keyBag()
const templateKey = keyBag()
const pathwayKey = keyBag()
const layoutKey = keyBag()

const layoutCadBeds = computed<BedInfo[]>(() =>
  layoutForm.rooms.flatMap((room) =>
    room.beds.map((bed) => ({
      id: bed.bedCode,
      wardName: '',
      roomNo: room.roomNo,
      bedCode: bed.bedCode,
      bedType: 'FORMAL' as const,
      roomType: '双人间' as const,
      genderLimit: '不限' as const,
      isolationLevel: '无' as const,
      dailyFee: 0,
      status: (bed.status as BedInfo['status']) || 'AVAILABLE',
      lockVersion: 1,
    })),
  ),
)
const layoutTitle = computed(() => {
  const ward = cfg.wards.value.find((item) => item.wardId === layoutForm.wardId)
  return ward ? `${ward.wardName} 床位布局` : '床位布局'
})

onMounted(() => {
  void cfg.loadAll().catch(() => undefined)
})

function openRoom(row?: (typeof cfg.roomTypes.value)[number]) {
  Object.assign(roomForm, row ? { ...row, description: row.description ?? '' } : blankRoom())
  resetKey(roomKey)
  roomOpen.value = true
}

function openCare(row?: (typeof cfg.careLevels.value)[number]) {
  Object.assign(careForm, row ? { ...row, description: row.description ?? '' } : blankCare())
  resetKey(careKey)
  careOpen.value = true
}

function openWard(row?: (typeof cfg.wards.value)[number]) {
  Object.assign(wardForm, row ? { ...row, location: row.location ?? '' } : blankWard())
  resetKey(wardKey)
  wardOpen.value = true
}

function openTemplate(row?: (typeof cfg.emrTemplates.value)[number]) {
  if (row) {
    Object.assign(templateForm, {
      ...row,
      promptCode: row.promptCode ?? '',
      description: row.description ?? '',
      effectiveFrom: row.effectiveFrom ?? '',
      schemaText: pretty(row.sectionSchema),
      contentText: pretty(row.defaultContent ?? {}),
    })
  } else {
    Object.assign(templateForm, blankTemplate())
  }
  schemaError.value = ''
  contentError.value = ''
  resetKey(templateKey)
  templateOpen.value = true
}

function openPathway(row?: (typeof cfg.clinicalPathways.value)[number]) {
  if (row) {
    pathwayForm.pathwayId = row.pathwayId
    pathwayForm.code = row.code
    pathwayForm.name = row.name
    pathwayForm.departmentId = row.departmentId ?? ''
    pathwayForm.diagnosisCode = row.diagnosisCode
    pathwayForm.diagnosisName = row.diagnosisName ?? ''
    pathwayForm.pathwayVersion = row.pathwayVersion
    pathwayForm.status = row.status
    pathwayForm.description = row.description ?? ''
    pathwayForm.effectiveFrom = row.effectiveFrom ?? ''
    pathwayForm.items = row.items.map((item) => ({ ...item, description: item.description ?? '' }))
  } else {
    const fresh = blankPathway()
    pathwayForm.pathwayId = fresh.pathwayId
    pathwayForm.code = fresh.code
    pathwayForm.name = fresh.name
    pathwayForm.departmentId = fresh.departmentId
    pathwayForm.diagnosisCode = fresh.diagnosisCode
    pathwayForm.diagnosisName = fresh.diagnosisName
    pathwayForm.pathwayVersion = fresh.pathwayVersion
    pathwayForm.status = fresh.status
    pathwayForm.description = fresh.description
    pathwayForm.effectiveFrom = fresh.effectiveFrom
    pathwayForm.items = fresh.items
  }
  resetKey(pathwayKey)
  pathwayOpen.value = true
}

async function openLayout(wardId: string) {
  layoutForm.wardId = wardId
  resetKey(layoutKey)
  try {
    const beds = await cfg.loadWardBeds(wardId)
    const cached = layoutCache.get(wardId)
    if (cached) {
      layoutForm.rooms = roomsFromLayout(cached, beds)
      layoutNeedsReview.value = false
    } else {
      layoutForm.rooms = groupBeds(beds)
      layoutNeedsReview.value = true
    }
    layoutOpen.value = true
  } catch {
    ElMessage.error(cfg.errorMessage.value || '床位加载失败')
  }
}

async function submitRoom() {
  if (!roomForm.typeCode.trim() || !roomForm.typeName.trim() || roomForm.bedCount < 1 || roomForm.dailyFee < 0) {
    ElMessage.warning('请填写房型编码、名称，床位数至少 1，日费用不能为负')
    return
  }
  const payload = {
    roomTypeId: roomForm.roomTypeId || undefined,
    typeCode: roomForm.typeCode.trim(),
    typeName: roomForm.typeName.trim(),
    bedCount: roomForm.bedCount,
    dailyFee: roomForm.dailyFee,
    description: roomForm.description.trim() || undefined,
    status: roomForm.status,
    sortNo: roomForm.sortNo,
  }
  try {
    await cfg.saveRoomType(payload, stableKey(roomKey, payload))
    roomOpen.value = false
    await cfg.loadAll()
    ElMessage.success('房型已保存')
  } catch {
    ElMessage.error(cfg.errorMessage.value || '保存失败')
  }
}

async function submitCare() {
  if (!careForm.levelCode.trim() || !careForm.levelName.trim() || careForm.levelOrder < 1 || careForm.dailyFee < 0) {
    ElMessage.warning('请填写级别编码、名称，顺序至少 1，日费用不能为负')
    return
  }
  const payload = {
    careLevelId: careForm.careLevelId || undefined,
    levelCode: careForm.levelCode.trim(),
    levelName: careForm.levelName.trim(),
    levelOrder: careForm.levelOrder,
    dailyFee: careForm.dailyFee,
    description: careForm.description.trim() || undefined,
    status: careForm.status,
    sortNo: careForm.sortNo,
  }
  try {
    await cfg.saveCareLevel(payload, stableKey(careKey, payload))
    careOpen.value = false
    await cfg.loadAll()
    ElMessage.success('护理级别已保存')
  } catch {
    ElMessage.error(cfg.errorMessage.value || '保存失败')
  }
}

async function submitWard() {
  if (!wardForm.wardCode.trim() || !wardForm.wardName.trim() || !wardForm.departmentId.trim()) {
    ElMessage.warning('请填写病区编码、名称并选择所属科室')
    return
  }
  const payload = {
    wardId: wardForm.wardId || undefined,
    wardCode: wardForm.wardCode.trim(),
    wardName: wardForm.wardName.trim(),
    departmentId: wardForm.departmentId.trim(),
    location: wardForm.location.trim() || undefined,
    genderPolicy: wardForm.genderPolicy,
    isolationSupported: wardForm.isolationSupported,
    status: wardForm.status,
  }
  try {
    await cfg.saveWard(payload, stableKey(wardKey, payload))
    wardOpen.value = false
    await cfg.loadAll()
    ElMessage.success('病区已保存')
  } catch {
    ElMessage.error(cfg.errorMessage.value || '保存失败')
  }
}

async function submitTemplate() {
  const schema = parseObject(templateForm.schemaText, '章节结构')
  const content = parseObject(templateForm.contentText, '默认内容')
  schemaError.value = schema.error
  contentError.value = content.error
  if (schema.error || content.error || !templateForm.code.trim() || !templateForm.name.trim()) {
    ElMessage.warning(schema.error || content.error || '请补全模板编码和名称')
    return
  }
  const payload = {
    templateId: templateForm.templateId || undefined,
    code: templateForm.code.trim(),
    recordType: templateForm.recordType,
    name: templateForm.name.trim(),
    templateVersion: templateForm.templateVersion.trim() || '1.0',
    sectionSchema: schema.value,
    promptCode: templateForm.promptCode.trim() || undefined,
    defaultContent: content.value,
    status: templateForm.status,
    effectiveFrom: templateForm.effectiveFrom || undefined,
    description: templateForm.description.trim() || undefined,
  }
  try {
    await cfg.saveEmrTemplate(payload, stableKey(templateKey, payload))
    templateOpen.value = false
    await cfg.loadAll()
    ElMessage.success('病历模板已保存')
  } catch {
    ElMessage.error(cfg.errorMessage.value || '保存失败')
  }
}

async function submitPathway() {
  if (!pathwayForm.code.trim() || !pathwayForm.name.trim() || !pathwayForm.diagnosisCode.trim()) {
    ElMessage.warning('请填写路径编码、名称和诊断编码')
    return
  }
  if (pathwayForm.items.some((item) => !item.title.trim())) {
    ElMessage.warning('路径项目标题不能为空')
    return
  }
  const payload = {
    pathwayId: pathwayForm.pathwayId || undefined,
    ...buildPathwayPayload(pathwayForm),
  }
  try {
    await cfg.saveClinicalPathway(payload, stableKey(pathwayKey, payload))
    pathwayOpen.value = false
    await cfg.loadAll()
    ElMessage.success('临床路径已保存')
  } catch {
    ElMessage.error(cfg.errorMessage.value || '保存失败')
  }
}

async function submitLayout() {
  if (layoutForm.rooms.length === 0) {
    ElMessage.warning('至少保留一间病房')
    return
  }
  const rooms: RoomLayout[] = layoutForm.rooms.map((room) => ({
    roomNo: room.roomNo.trim(),
    roomTypeId: room.roomTypeId,
    floorNo: room.floorNo.trim() || undefined,
    genderRestriction: room.genderRestriction,
    isolationLevel: room.isolationLevel,
    beds: room.beds.map((bed) => ({
      bedCode: bed.bedCode.trim(),
      bedType: bed.bedType,
      status: bed.protectedBed ? 'AVAILABLE' : bed.status,
    })),
  }))
  if (rooms.some((room) => !room.roomNo || !room.roomTypeId || room.beds.some((bed) => !bed.bedCode))) {
    ElMessage.warning('病房号、房型和床位号都不能为空')
    return
  }
  try {
    const saved = await cfg.saveWardLayout(layoutForm.wardId, rooms, stableKey(layoutKey, rooms))
    layoutCache.set(layoutForm.wardId, saved)
    layoutNeedsReview.value = false
    layoutOpen.value = false
    ElMessage.success('布局已更新。已占用床位保持原状态，未再列出的空闲床位已停用。')
  } catch {
    ElMessage.error(cfg.errorMessage.value || '布局保存失败')
  }
}

function formatSchema() {
  const parsed = parseObject(templateForm.schemaText, '章节结构')
  schemaError.value = parsed.error
  if (!parsed.error) {
    templateForm.schemaText = JSON.stringify(parsed.value, null, 2)
  }
}

function formatContent() {
  const parsed = parseObject(templateForm.contentText, '默认内容')
  contentError.value = parsed.error
  if (!parsed.error) {
    templateForm.contentText = JSON.stringify(parsed.value, null, 2)
  }
}

function addPathwayItem() {
  pathwayForm.items.push({
    category: 'ORDER',
    title: '',
    description: '',
    offsetHours: 0,
    dueOffsetHours: null,
    required: true,
    condition: null,
    action: null,
    sortNo: pathwayForm.items.length + 1,
  })
}

function moveItem(index: number, offset: number) {
  const target = index + offset
  if (target < 0 || target >= pathwayForm.items.length) {
    return
  }
  const [item] = pathwayForm.items.splice(index, 1)
  pathwayForm.items.splice(target, 0, item)
}

function addLayoutRoom() {
  layoutForm.rooms.push({
    roomNo: '',
    roomTypeId: cfg.roomTypes.value[0]?.roomTypeId ?? '',
    floorNo: '',
    genderRestriction: 'MIXED',
    isolationLevel: 'NONE',
    beds: [{ bedCode: '', bedType: 'STANDARD', status: 'AVAILABLE', protectedBed: false }],
  })
}

function addLayoutBed(room: LayoutRoom) {
  room.beds.push({ bedCode: '', bedType: 'STANDARD', status: 'AVAILABLE', protectedBed: false })
}

function removeLayoutBed(room: LayoutRoom, index: number) {
  if (room.beds[index]?.protectedBed) {
    return
  }
  room.beds.splice(index, 1)
}

function removeLayoutRoom(index: number) {
  if (layoutForm.rooms[index]?.beds.some((bed) => bed.protectedBed)) {
    ElMessage.warning('病房里还有在院或预留床位，不能整间移除')
    return
  }
  layoutForm.rooms.splice(index, 1)
}

function groupBeds(beds: BedResource[]): LayoutRoom[] {
  const fallbackType = cfg.roomTypes.value[0]?.roomTypeId ?? ''
  const rooms = new Map<string, LayoutRoom>()
  for (const bed of beds) {
    if (bed.status === 'DISABLED') {
      continue
    }
    const roomNo = bed.roomNo || bed.roomId
    const room = rooms.get(roomNo) ?? {
      roomNo,
      roomTypeId: fallbackType,
      floorNo: '',
      genderRestriction: 'MIXED',
      isolationLevel: 'NONE',
      beds: [],
    }
    room.beds.push(layoutBed(bed.bedCode, bed.bedType, bed.status))
    rooms.set(roomNo, room)
  }
  return [...rooms.values()]
}

function roomsFromLayout(layout: WardLayout, beds: BedResource[]): LayoutRoom[] {
  const live = new Map<string, BedResource>()
  for (const bed of beds) {
    if (bed.status === 'DISABLED') {
      continue
    }
    live.set(`${bed.roomNo || bed.roomId}|${bed.bedCode}`, bed)
  }
  return layout.rooms.map((room) => ({
    roomNo: room.roomNo,
    roomTypeId: room.roomTypeId,
    floorNo: room.floorNo ?? '',
    genderRestriction: room.genderRestriction,
    isolationLevel: room.isolationLevel,
    beds: room.beds
      .filter((bed) => bed.status !== 'DISABLED')
      .map((bed) => {
        const current = live.get(`${room.roomNo}|${bed.bedCode}`)
        return layoutBed(bed.bedCode, current?.bedType ?? bed.bedType, current?.status ?? bed.status)
      }),
  }))
}

function layoutBed(bedCode: string, bedType: string, status: string): LayoutBed {
  const protectedBed = status === 'OCCUPIED' || status === 'RESERVED'
  const editable = status === 'MAINTENANCE' || status === 'DISABLED' ? status : 'AVAILABLE'
  return {
    bedCode,
    bedType,
    status: protectedBed ? 'AVAILABLE' : editable,
    protectedBed,
    liveStatus: status,
  }
}

function itemJson(value: PathwayItem['condition']): string {
  return value ? JSON.stringify(value) : ''
}

function onConditionChange(item: PathwayItem, raw: string) {
  updateItemJson(item, 'condition', raw)
}

function onActionChange(item: PathwayItem, raw: string) {
  updateItemJson(item, 'action', raw)
}

function updateItemJson(item: PathwayItem, key: 'condition' | 'action', raw: string) {
  const text = raw.trim()
  if (!text) {
    item[key] = null
    return
  }
  try {
    const parsed = JSON.parse(text) as unknown
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      ElMessage.warning('条件与动作必须是 JSON 对象')
      return
    }
    item[key] = parsed as Record<string, unknown>
  } catch {
    ElMessage.warning('条件或动作不是合法 JSON')
  }
}

function parseObject(text: string, label: string): { value: Record<string, unknown>; error: string } {
  try {
    const value = JSON.parse(text) as unknown
    if (!value || typeof value !== 'object' || Array.isArray(value)) {
      return { value: {}, error: `${label}必须是 JSON 对象` }
    }
    return { value: value as Record<string, unknown>, error: '' }
  } catch {
    return { value: {}, error: `${label}不是合法 JSON` }
  }
}

function pretty(value: unknown): string {
  return JSON.stringify(value ?? {}, null, 2)
}

function blankRoom() {
  return { roomTypeId: '', typeCode: '', typeName: '', bedCount: 1, dailyFee: 0, description: '', status: 'ACTIVE', sortNo: 0 }
}

function blankCare() {
  return { careLevelId: '', levelCode: '', levelName: '', levelOrder: 1, dailyFee: 0, description: '', status: 'ACTIVE', sortNo: 0 }
}

function blankWard() {
  return {
    wardId: '',
    wardCode: '',
    wardName: '',
    departmentId: '',
    location: '',
    genderPolicy: 'MIXED',
    isolationSupported: false,
    status: 'ACTIVE',
  }
}

function blankTemplate() {
  return {
    templateId: '',
    code: '',
    recordType: 'ADMISSION',
    name: '',
    templateVersion: '1.0',
    promptCode: '',
    description: '',
    effectiveFrom: '',
    status: 'DRAFT',
    schemaText: '{\n  "sections": []\n}',
    contentText: '{}',
  }
}

function blankPathway() {
  return {
    pathwayId: '',
    code: '',
    name: '',
    departmentId: '',
    diagnosisCode: '',
    diagnosisName: '',
    pathwayVersion: '1.0',
    status: 'DRAFT',
    description: '',
    effectiveFrom: '',
    items: [] as PathwayItem[],
  }
}

function keyBag() {
  return { key: '', fingerprint: '' }
}

function resetKey(bag: { key: string; fingerprint: string }) {
  bag.key = ''
  bag.fingerprint = ''
}

function stableKey(bag: { key: string; fingerprint: string }, payload: unknown) {
  const fingerprint = JSON.stringify(payload)
  if (!bag.key || bag.fingerprint !== fingerprint) {
    const raw = globalThis.crypto?.randomUUID?.() ?? `${Date.now().toString(36)}-${Math.random().toString(36).slice(2)}`
    bag.key = raw.replace(/-/g, '').slice(0, 32)
    bag.fingerprint = fingerprint
  }
  return bag.key
}

interface LayoutBed {
  bedCode: string
  bedType: string
  status: string
  protectedBed: boolean
  liveStatus?: string
}

interface LayoutRoom {
  roomNo: string
  roomTypeId: string
  floorNo: string
  genderRestriction: string
  isolationLevel: string
  beds: LayoutBed[]
}

  return {
    RECORD_TYPES, TEMPLATE_STATUS, ACTIVE_STATUS, PATHWAY_STATUS, ITEM_CATEGORIES, GENDER, ISOLATION, BED_TYPES, BED_STATUS, cfg, roomOpen, careOpen, wardOpen, templateOpen, pathwayOpen, layoutOpen, schemaError, contentError, layoutNeedsReview, layoutCache, roomForm, careForm, wardForm, templateForm, pathwayForm, layoutForm, roomKey, careKey, wardKey, templateKey, pathwayKey, layoutKey, layoutCadBeds, layoutTitle, openRoom, openCare, openWard, openTemplate, openPathway, openLayout, submitRoom, submitCare, submitWard, submitTemplate, submitPathway, submitLayout, formatSchema, formatContent, addPathwayItem, moveItem, addLayoutRoom, addLayoutBed, removeLayoutBed, removeLayoutRoom, groupBeds, roomsFromLayout, layoutBed, itemJson, onConditionChange, onActionChange, updateItemJson, parseObject, pretty, blankRoom, blankCare, blankWard, blankTemplate, blankPathway, keyBag, resetKey, stableKey
  }
}
