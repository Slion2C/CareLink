<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import AppShell from '@/components/AppShell.vue'
import { bedStatusLabel, labelOf, nameWithId, pathwayItemCategoryLabel } from '@/utils/labels'
import CanvasBedMap, { type BedInfo } from '@/components/CanvasBedMap.vue'
import AdvancedConfigPanels from '@/components/AdvancedConfigPanels.vue'
import { useConfig } from '@/composables/useConfig'
import type { BedResource, PathwayItem, RoomLayout, WardLayout } from '@/api/config'
import { buildPathwayPayload } from '@/utils/pathwayPayload'
import { DEPARTMENT_OPTIONS } from '@/utils/clinicalDictionaries'

const RECORD_TYPES = ['ADMISSION', 'FIRST_COURSE', 'WARD_ROUND', 'DAILY_COURSE', 'RESCUE', 'OPERATION', 'DISCHARGE', 'SUMMARY', 'OUTPATIENT_INITIAL', 'OUTPATIENT_FOLLOWUP']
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
</script>

<template>
  <AppShell title="基础配置">
    <el-alert
      v-if="cfg.errorMessage.value"
      :title="cfg.errorMessage.value"
      type="error"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
    />
    <section class="config-card">
    <el-tabs>
      <el-tab-pane label="房型字典">
        <el-button type="primary" @click="openRoom()">新建房型</el-button>
        <el-table v-loading="cfg.loading.value" :data="cfg.roomTypes.value" style="margin-top: 12px">
          <el-table-column prop="typeCode" label="编码" />
          <el-table-column prop="typeName" label="名称" />
          <el-table-column prop="bedCount" label="床位数" width="90" />
          <el-table-column prop="dailyFee" label="日费用" width="100" />
          <el-table-column label="状态" width="110"><template #default="{ row }">{{ labelOf(row.status) }}</template></el-table-column>
          <el-table-column label="操作" width="90">
            <template #default="{ row }">
              <el-button link type="primary" @click="openRoom(row)">编辑</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="护理级别">
        <el-button type="primary" @click="openCare()">新建级别</el-button>
        <el-table v-loading="cfg.loading.value" :data="cfg.careLevels.value" style="margin-top: 12px">
          <el-table-column prop="levelCode" label="编码" />
          <el-table-column prop="levelName" label="名称" />
          <el-table-column prop="levelOrder" label="顺序" width="80" />
          <el-table-column prop="dailyFee" label="日费用" width="100" />
          <el-table-column label="状态" width="110"><template #default="{ row }">{{ labelOf(row.status) }}</template></el-table-column>
          <el-table-column label="操作" width="90">
            <template #default="{ row }">
              <el-button link type="primary" @click="openCare(row)">编辑</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="病区与床位布局">
        <el-button type="primary" @click="openWard()">新建病区</el-button>
        <el-table v-loading="cfg.loading.value" :data="cfg.wards.value" style="margin-top: 12px">
          <el-table-column prop="wardCode" label="编码" />
          <el-table-column prop="wardName" label="名称" />
          <el-table-column label="科室">
            <template #default="{ row }">{{ nameWithId(row.departmentName, row.departmentId, '名称未记录') }}</template>
          </el-table-column>
          <el-table-column label="性别策略" width="110"><template #default="{ row }">{{ labelOf(row.genderPolicy) }}</template></el-table-column>
          <el-table-column label="状态" width="110"><template #default="{ row }">{{ labelOf(row.status) }}</template></el-table-column>
          <el-table-column label="操作" width="180">
            <template #default="{ row }">
              <el-button link type="primary" @click="openWard(row)">编辑</el-button>
              <el-button link type="primary" @click="openLayout(row.wardId)">床位布局</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="病历模板">
        <el-button type="primary" @click="openTemplate()">新建模板</el-button>
        <el-table v-loading="cfg.loading.value" :data="cfg.emrTemplates.value" style="margin-top: 12px">
          <el-table-column prop="code" label="编码" />
          <el-table-column prop="name" label="名称" />
          <el-table-column label="文书类型"><template #default="{ row }">{{ labelOf(row.recordType) }}</template></el-table-column>
          <el-table-column prop="templateVersion" label="版本" width="90" />
          <el-table-column label="状态" width="110"><template #default="{ row }">{{ labelOf(row.status) }}</template></el-table-column>
          <el-table-column label="操作" width="90">
            <template #default="{ row }">
              <el-button link type="primary" @click="openTemplate(row)">编辑</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="临床路径">
        <el-button type="primary" @click="openPathway()">新建路径</el-button>
        <el-table v-loading="cfg.loading.value" :data="cfg.clinicalPathways.value" style="margin-top: 12px">
          <el-table-column prop="code" label="编码" />
          <el-table-column prop="name" label="名称" />
          <el-table-column prop="diagnosisCode" label="诊断" width="120" />
          <el-table-column prop="pathwayVersion" label="版本" width="90" />
          <el-table-column label="状态" width="110"><template #default="{ row }">{{ labelOf(row.status) }}</template></el-table-column>
          <el-table-column label="项目数" width="90">
            <template #default="{ row }">{{ row.items?.length ?? 0 }}</template>
          </el-table-column>
          <el-table-column label="操作" width="90">
            <template #default="{ row }">
              <el-button link type="primary" @click="openPathway(row)">编辑</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="楼层 CAD 布局">
        <AdvancedConfigPanels mode="floor" />
      </el-tab-pane>

      <el-tab-pane label="责任护士分区">
        <AdvancedConfigPanels mode="zone" />
      </el-tab-pane>

      <el-tab-pane label="RAG 知识与 Skill">
        <AdvancedConfigPanels mode="rag" />
      </el-tab-pane>
    </el-tabs>
    </section>

    <el-drawer v-model="roomOpen" title="房型" size="420px">
      <el-form label-position="top">
        <el-form-item label="编码" required><el-input v-model="roomForm.typeCode" /></el-form-item>
        <el-form-item label="名称" required><el-input v-model="roomForm.typeName" /></el-form-item>
        <el-form-item label="床位数" required><el-input-number v-model="roomForm.bedCount" :min="1" /></el-form-item>
        <el-form-item label="日费用" required><el-input-number v-model="roomForm.dailyFee" :min="0" :precision="2" /></el-form-item>
        <el-form-item label="说明"><el-input v-model="roomForm.description" /></el-form-item>
        <el-form-item label="状态">
          <el-select v-model="roomForm.status"><el-option v-for="item in ACTIVE_STATUS" :key="item" :label="labelOf(item)" :value="item" /></el-select>
        </el-form-item>
        <el-button type="primary" :loading="cfg.saving.value" :disabled="cfg.saving.value" @click="submitRoom">保存</el-button>
      </el-form>
    </el-drawer>

    <el-drawer v-model="careOpen" title="护理级别" size="420px">
      <el-form label-position="top">
        <el-form-item label="编码" required><el-input v-model="careForm.levelCode" /></el-form-item>
        <el-form-item label="名称" required><el-input v-model="careForm.levelName" /></el-form-item>
        <el-form-item label="顺序" required><el-input-number v-model="careForm.levelOrder" :min="1" /></el-form-item>
        <el-form-item label="日费用" required><el-input-number v-model="careForm.dailyFee" :min="0" :precision="2" /></el-form-item>
        <el-form-item label="说明"><el-input v-model="careForm.description" /></el-form-item>
        <el-form-item label="状态">
          <el-select v-model="careForm.status"><el-option v-for="item in ACTIVE_STATUS" :key="item" :label="labelOf(item)" :value="item" /></el-select>
        </el-form-item>
        <el-button type="primary" :loading="cfg.saving.value" :disabled="cfg.saving.value" @click="submitCare">保存</el-button>
      </el-form>
    </el-drawer>

    <el-drawer v-model="wardOpen" title="病区" size="420px">
      <el-form label-position="top">
        <el-form-item label="编码" required><el-input v-model="wardForm.wardCode" /></el-form-item>
        <el-form-item label="名称" required><el-input v-model="wardForm.wardName" /></el-form-item>
        <el-form-item label="所属科室" required>
          <el-select v-model="wardForm.departmentId" filterable allow-create default-first-option placeholder="选择科室" style="width: 100%">
            <el-option v-for="item in DEPARTMENT_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="位置"><el-input v-model="wardForm.location" /></el-form-item>
        <el-form-item label="性别策略">
          <el-select v-model="wardForm.genderPolicy"><el-option v-for="item in GENDER" :key="item" :label="labelOf(item)" :value="item" /></el-select>
        </el-form-item>
        <el-form-item label="支持隔离"><el-switch v-model="wardForm.isolationSupported" /></el-form-item>
        <el-form-item label="状态">
          <el-select v-model="wardForm.status"><el-option v-for="item in ACTIVE_STATUS" :key="item" :label="labelOf(item)" :value="item" /></el-select>
        </el-form-item>
        <el-button type="primary" :loading="cfg.saving.value" :disabled="cfg.saving.value" @click="submitWard">保存</el-button>
      </el-form>
    </el-drawer>

    <el-drawer v-model="templateOpen" title="病历模板" size="560px">
      <el-form label-position="top">
        <el-form-item label="编码" required><el-input v-model="templateForm.code" /></el-form-item>
        <el-form-item label="名称" required><el-input v-model="templateForm.name" /></el-form-item>
        <el-form-item label="文书类型">
          <el-select v-model="templateForm.recordType"><el-option v-if="templateForm.recordType && !RECORD_TYPES.includes(templateForm.recordType)" :label="labelOf(templateForm.recordType)" :value="templateForm.recordType" disabled /><el-option v-for="item in RECORD_TYPES" :key="item" :label="labelOf(item)" :value="item" /></el-select>
        </el-form-item>
        <el-form-item label="版本"><el-input v-model="templateForm.templateVersion" /></el-form-item>
        <el-form-item label="提示词编码"><el-input v-model="templateForm.promptCode" /></el-form-item>
        <el-form-item label="生效日期"><el-input v-model="templateForm.effectiveFrom" placeholder="YYYY-MM-DD" /></el-form-item>
        <el-form-item label="说明"><el-input v-model="templateForm.description" type="textarea" :rows="2" /></el-form-item>
        <el-form-item label="章节结构 JSON" :error="schemaError">
          <el-input v-model="templateForm.schemaText" type="textarea" :rows="8" @blur="formatSchema" />
          <el-button style="margin-top: 8px" @click="formatSchema">格式化并校验</el-button>
        </el-form-item>
        <el-form-item label="默认内容 JSON" :error="contentError">
          <el-input v-model="templateForm.contentText" type="textarea" :rows="6" @blur="formatContent" />
          <el-button style="margin-top: 8px" @click="formatContent">格式化并校验</el-button>
        </el-form-item>
        <el-form-item label="状态">
          <el-select v-model="templateForm.status"><el-option v-for="item in TEMPLATE_STATUS" :key="item" :label="labelOf(item)" :value="item" /></el-select>
        </el-form-item>
        <el-button type="primary" :loading="cfg.saving.value" :disabled="cfg.saving.value" @click="submitTemplate">保存</el-button>
      </el-form>
    </el-drawer>

    <el-drawer v-model="pathwayOpen" title="临床路径" size="640px">
      <el-form label-position="top">
        <el-form-item label="编码" required><el-input v-model="pathwayForm.code" /></el-form-item>
        <el-form-item label="名称" required><el-input v-model="pathwayForm.name" /></el-form-item>
        <el-form-item label="适用科室">
          <el-select v-model="pathwayForm.departmentId" filterable allow-create default-first-option clearable placeholder="可空；选择已有科室" style="width: 100%">
            <el-option v-for="item in DEPARTMENT_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="诊断编码" required><el-input v-model="pathwayForm.diagnosisCode" /></el-form-item>
        <el-form-item label="诊断名称"><el-input v-model="pathwayForm.diagnosisName" /></el-form-item>
        <el-form-item label="版本"><el-input v-model="pathwayForm.pathwayVersion" /></el-form-item>
        <el-form-item label="状态">
          <el-select v-model="pathwayForm.status"><el-option v-for="item in PATHWAY_STATUS" :key="item" :label="labelOf(item)" :value="item" /></el-select>
        </el-form-item>
        <div class="items">
          <div class="items__head">
            <strong>路径项目</strong>
            <el-button size="small" @click="addPathwayItem">添加</el-button>
          </div>
          <div v-for="(item, index) in pathwayForm.items" :key="index" class="items__row">
            <el-select v-model="item.category" style="width: 160px">
              <el-option v-for="category in ITEM_CATEGORIES" :key="category" :label="pathwayItemCategoryLabel(category)" :value="category" />
            </el-select>
            <el-input v-model="item.title" placeholder="标题" />
            <el-input-number v-model="item.offsetHours" :min="0" />
            <el-input-number v-model="item.dueOffsetHours" :min="0" :value-on-clear="null" placeholder="时限" />
            <el-checkbox v-model="item.required">必做</el-checkbox>
            <span v-if="item.condition" class="hint">已保留触发条件</span>
            <span v-if="item.action" class="hint">已保留标准动作</span>
            <el-input
              :model-value="itemJson(item.condition)"
              type="textarea"
              :rows="2"
              placeholder="condition JSON"
              @change="onConditionChange(item, $event)"
            />
            <el-input
              :model-value="itemJson(item.action)"
              type="textarea"
              :rows="2"
              placeholder="action JSON"
              @change="onActionChange(item, $event)"
            />
            <el-button :disabled="index === 0" @click="moveItem(index, -1)">上移</el-button>
            <el-button :disabled="index === pathwayForm.items.length - 1" @click="moveItem(index, 1)">下移</el-button>
            <el-button type="danger" link @click="pathwayForm.items.splice(index, 1)">删除</el-button>
          </div>
        </div>
        <el-button type="primary" :loading="cfg.saving.value" :disabled="cfg.saving.value" @click="submitPathway">保存</el-button>
      </el-form>
    </el-drawer>

    <el-drawer v-model="layoutOpen" :title="layoutTitle" size="760px">
      <el-alert
        v-if="layoutNeedsReview"
        title="首次维护请核对各病房的房型、楼层、性别与隔离配置"
        type="warning"
        show-icon
        :closable="false"
        style="margin-bottom: 12px"
      />
      <CanvasBedMap
        floor="3F"
        :beds="layoutCadBeds"
        active-filter="ALL"
        :ai-recommended-map="new Map()"
        :critical-bed-nos="new Set()"
        :allergy-bed-nos="new Set()"
        config-mode
      />
      <p class="hint">在院和已预约床位不能删除，也不能改成停用或维护。未再提交的空闲床位会逻辑停用。</p>
      <div v-for="(room, roomIndex) in layoutForm.rooms" :key="roomIndex" class="room">
        <div class="room__head">
          <el-input v-model="room.roomNo" placeholder="病房号" style="width: 120px" />
          <el-select v-model="room.roomTypeId" placeholder="房型" style="width: 180px">
            <el-option v-for="type in cfg.roomTypes.value" :key="type.roomTypeId" :label="type.typeName" :value="type.roomTypeId" />
          </el-select>
          <el-input v-model="room.floorNo" placeholder="楼层" style="width: 90px" />
          <el-select v-model="room.genderRestriction" style="width: 120px">
            <el-option v-for="item in GENDER" :key="item" :label="labelOf(item)" :value="item" />
          </el-select>
          <el-select v-model="room.isolationLevel" style="width: 140px">
            <el-option v-for="item in ISOLATION" :key="item" :label="labelOf(item)" :value="item" />
          </el-select>
          <el-button type="danger" link @click="removeLayoutRoom(roomIndex)">移除病房</el-button>
        </div>
        <div v-for="(bed, bedIndex) in room.beds" :key="bedIndex" class="bed">
          <el-tag v-if="bed.protectedBed" type="danger">{{ bedStatusLabel(bed.liveStatus) }}</el-tag>
          <el-input v-model="bed.bedCode" :disabled="bed.protectedBed" placeholder="床位号" style="width: 140px" />
          <el-select v-model="bed.bedType" :disabled="bed.protectedBed" style="width: 140px">
            <el-option v-for="item in BED_TYPES" :key="item" :label="labelOf(item)" :value="item" />
          </el-select>
          <el-select v-model="bed.status" :disabled="bed.protectedBed" style="width: 160px">
            <el-option v-for="item in BED_STATUS" :key="item" :label="bedStatusLabel(item)" :value="item" />
          </el-select>
          <el-button type="danger" link :disabled="bed.protectedBed" @click="removeLayoutBed(room, bedIndex)">删除</el-button>
        </div>
        <el-button size="small" @click="addLayoutBed(room)">加床位</el-button>
      </div>
      <el-button style="margin-top: 12px" @click="addLayoutRoom">加病房</el-button>
      <div style="margin-top: 16px">
        <el-button type="primary" :loading="cfg.saving.value" :disabled="cfg.saving.value" @click="submitLayout">提交布局</el-button>
      </div>
    </el-drawer>
  </AppShell>
</template>

<style scoped>
.config-card {
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  padding: 8px 20px 20px;
  box-shadow: var(--shadow-sm);
}

.hint,
.room {
  margin-bottom: 12px;
}

.hint {
  color: var(--muted);
  font-size: 12px;
  line-height: 1.5;
}

.room,
.bed,
.room__head,
.items__row,
.items__head {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}

.room {
  flex-direction: column;
  align-items: stretch;
  padding: 12px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface-subtle, var(--bg));
}

.room__head {
  padding-bottom: 10px;
  border-bottom: 1px solid var(--border);
}

.bed {
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: var(--radius-sm, 6px);
  background: var(--surface);
  transition:
    border-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    box-shadow var(--duration-fast, 140ms) var(--ease-out, ease-out);
}

.bed:hover {
  border-color: color-mix(in oklch, var(--accent) 40%, var(--border));
  box-shadow: var(--shadow-sm);
}

.items {
  display: grid;
  gap: 8px;
  margin-bottom: 12px;
}

.items__head {
  justify-content: space-between;
  padding: 6px 10px;
  border: 1px solid var(--border);
  border-radius: var(--radius-sm, 6px);
  background: var(--fg-soft);
  color: var(--muted);
  font-size: 12px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}

.items__row {
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface);
  font-variant-numeric: tabular-nums;
}

.items__row :deep(.el-input),
.items__row :deep(.el-select),
.room__head :deep(.el-input),
.room__head :deep(.el-select),
.bed :deep(.el-input),
.bed :deep(.el-select) {
  min-width: 0;
}

.config-card :deep(.el-button:focus-visible),
:deep(.el-drawer .el-button:focus-visible) {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

.config-card :deep(.el-table) {
  font-variant-numeric: tabular-nums;
}

@media (max-width: 768px) {
  .config-card {
    padding: 8px 12px 16px;
  }

  .room__head,
  .bed,
  .items__row {
    gap: 8px;
  }

  .room__head :deep(.el-input),
  .room__head :deep(.el-select),
  .bed :deep(.el-input),
  .bed :deep(.el-select),
  .items__row :deep(.el-input:not(.el-input--textarea)),
  .items__row :deep(.el-select),
  .items__row :deep(.el-input-number) {
    width: 100% !important;
    flex: 1 1 100%;
  }

  .items__row :deep(.el-textarea) {
    width: 100%;
    flex: 1 1 100%;
  }
}

@media (prefers-reduced-motion: reduce) {
  .bed {
    transition: none;
  }
}
</style>
