<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { fmtDateTime, labelOf } from '@/utils/labels'
import { safeMessage } from '@/composables/clinicalAsync'
import { DEPARTMENT_OPTIONS, NURSE_OPTIONS } from '@/utils/clinicalDictionaries'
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

const props = defineProps<{ mode: 'floor' | 'zone' | 'rag' }>()


const adv = useAdvancedConfig()

const selectedWardId = ref('')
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
  roomIdsText: '',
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
  await loadModeData()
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
  selectedWardId.value = wardId
  await loadModeData()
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

function openZoneCreate() {
  zoneForm.zoneId = ''
  zoneForm.zoneCode = ''
  zoneForm.zoneName = ''
  zoneForm.primaryNurseId = ''
  zoneForm.allowSoloHighRisk = false
  zoneForm.status = 'ACTIVE'
  zoneForm.roomIdsText = ''
  zoneDialogOpen.value = true
}

function openZoneEdit(row: NurseZone) {
  zoneForm.zoneId = row.zoneId
  zoneForm.zoneCode = row.zoneCode
  zoneForm.zoneName = row.zoneName
  zoneForm.primaryNurseId = row.primaryNurseId ?? ''
  zoneForm.allowSoloHighRisk = row.allowSoloHighRisk
  zoneForm.status = row.status
  zoneForm.roomIdsText = row.rooms.map((room) => room.roomId).join(', ')
  zoneDialogOpen.value = true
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
  const roomIds = parseIdList(zoneForm.roomIdsText)
  if (roomIds.some((id) => !/^[1-9]\d*$/.test(id))) {
    safeMessage('warning', '所辖病房 ID 必须为正整数，建议使用英文逗号分隔')
    return
  }
  const payload = {
    zoneCode: zoneForm.zoneCode.trim(),
    zoneName: zoneForm.zoneName.trim(),
    primaryNurseId: zoneForm.primaryNurseId.trim() || null,
    allowSoloHighRisk: zoneForm.allowSoloHighRisk,
    status: zoneForm.status,
    roomIds,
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
  const parsed = parseJsonScopeText(skillForm.ragScopeText, 'ragScope')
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
  const parsedScope = parseJsonScopeText(skillForm.ragScopeText, 'ragScope')
  skillScopeError.value = parsedScope.error
  if (parsedScope.error || !parsedScope.value) {
    safeMessage('warning', parsedScope.error || 'ragScope 不合法')
    return
  }
  if (typeof skillForm.topK !== 'number' || !Number.isInteger(skillForm.topK)
    || skillForm.topK < 1 || skillForm.topK > 50) {
    safeMessage('warning', 'topK 必须为 1～50 的整数')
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
</script>

<template>
  <div class="adv-panel">
    <el-alert
      v-if="adv.errorMessage.value"
      :title="adv.errorMessage.value"
      type="error"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
    />

    <!-- 楼层 CAD 布局 -->
    <section v-if="props.mode === 'floor'">
      <div class="adv-toolbar">
        <el-select
          :model-value="selectedWardId"
          placeholder="选择病区"
          style="width: 220px"
          @change="changeWard"
        >
          <el-option
            v-for="ward in adv.wards.value"
            :key="ward.wardId"
            :label="`${ward.wardName} ${ward.wardCode}`"
            :value="ward.wardId"
          />
        </el-select>
        <el-input
          v-model="floorCodeFilter"
          placeholder="楼层编码过滤（如 3F）"
          clearable
          style="width: 180px"
          @change="reloadFloorLayouts"
        />
        <el-button @click="reloadFloorLayouts">查询</el-button>
        <el-button type="primary" @click="openFloorCreate">保存新版本</el-button>
      </div>

      <el-table v-loading="adv.loading.value" :data="adv.floorLayouts.value" row-key="layoutId">
        <el-table-column prop="floorCode" label="楼层" width="90" />
        <el-table-column prop="layoutVersion" label="版本" width="80" />
        <el-table-column label="激活" width="90">
          <template #default="{ row }">
            <el-tag :type="row.active ? 'success' : 'info'" size="small">
              {{ row.active ? '当前生效' : '历史版本' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="updatedBy" label="更新人" width="120" />
        <el-table-column label="创建时间" min-width="160"><template #default="{ row }">{{ fmtDateTime(row.createdAt) }}</template></el-table-column>
        <el-table-column label="更新时间" min-width="160"><template #default="{ row }">{{ fmtDateTime(row.updatedAt) }}</template></el-table-column>
        <el-table-column label="布局摘要" min-width="220">
          <template #default="{ row }">
            <code class="adv-json">{{ prettyJson(row.layout) }}</code>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="190">
          <template #default="{ row }">
            <el-button link type="primary" @click="openFloorView(row)">查看</el-button>
            <el-button link type="primary" @click="openFloorEdit(row)">编辑新版本</el-button>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <!-- 责任护士分区 -->
    <section v-else-if="props.mode === 'zone'">
      <div class="adv-toolbar">
        <el-select
          :model-value="selectedWardId"
          placeholder="选择病区"
          style="width: 220px"
          @change="changeWard"
        >
          <el-option
            v-for="ward in adv.wards.value"
            :key="ward.wardId"
            :label="`${ward.wardName} ${ward.wardCode}`"
            :value="ward.wardId"
          />
        </el-select>
        <el-button @click="reloadNurseZones">刷新</el-button>
        <el-button type="primary" @click="openZoneCreate">新建分区</el-button>
      </div>

      <el-table v-loading="adv.loading.value" :data="adv.nurseZones.value" row-key="zoneId">
        <el-table-column prop="zoneCode" label="分区编码" width="100" />
        <el-table-column prop="zoneName" label="分区名称" min-width="130" />
        <el-table-column label="责任护士" min-width="140">
          <template #default="{ row }">
            <span>{{ row.primaryNurseName || row.primaryNurseId || '未指定' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="高危独立主核" width="140">
          <template #default="{ row }">
            <el-tag v-if="row.allowSoloHighRisk" type="danger" size="small">高危独立主核</el-tag>
            <el-tag v-else type="info" size="small">需搭班</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100"><template #default="{ row }">{{ labelOf(row.status) }}</template></el-table-column>
        <el-table-column label="所辖病房" min-width="200">
          <template #default="{ row }">
            <el-tag
              v-for="room in row.rooms"
              :key="room.roomId"
              size="small"
              style="margin: 2px 4px 2px 0"
            >
              {{ room.roomNo ? `${room.roomNo} 房` : '病房' }}
            </el-tag>
            <span v-if="row.rooms.length === 0" class="adv-muted">未绑定病房</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="90">
          <template #default="{ row }">
            <el-button link type="primary" @click="openZoneEdit(row)">编辑</el-button>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <!-- RAG 知识与 Skill 路由 -->
    <section v-else-if="props.mode === 'rag'">
      <h3 class="adv-heading">RAG 知识文档</h3>
      <div class="adv-toolbar">
        <el-select v-model="docSourceTypeFilter" clearable placeholder="来源类型" style="width: 160px" @change="reloadRagDocs">
          <el-option v-for="item in DOC_SOURCE_TYPES" :key="item" :label="labelOf(item)" :value="item" />
        </el-select>
        <el-select v-model="docStatusFilter" clearable placeholder="状态" style="width: 150px" @change="reloadRagDocs">
          <el-option v-for="item in DOC_STATUSES" :key="item" :label="labelOf(item)" :value="item" />
        </el-select>
        <el-button @click="reloadRagDocs">刷新</el-button>
        <el-button type="primary" @click="openDocCreate">新建文档</el-button>
      </div>

      <el-table v-loading="adv.loading.value" :data="adv.ragDocs.value" row-key="docId">
        <el-table-column prop="docCode" label="文档编码" width="120" />
        <el-table-column prop="docTitle" label="标题" min-width="170" />
        <el-table-column label="来源" width="110"><template #default="{ row }">{{ labelOf(row.sourceType) }}</template></el-table-column>
        <el-table-column prop="version" label="版本" width="90" />
        <el-table-column prop="authorityScore" label="权威分" width="90" />
        <el-table-column prop="ownerDept" label="维护科室" width="120" />
        <el-table-column label="受控文件 ID" width="130">
          <template #default="{ row }">
            <span>{{ row.fileId ? '已关联文件' : '未关联' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="110"><template #default="{ row }">{{ labelOf(row.status) }}</template></el-table-column>
        <el-table-column label="操作" width="90">
          <template #default="{ row }">
            <el-button link type="primary" @click="openDocEdit(row)">编辑</el-button>
          </template>
        </el-table-column>
      </el-table>

      <h3 class="adv-heading" style="margin-top: 20px">RAG Skill 路由</h3>
      <div class="adv-toolbar">
        <el-button @click="reloadRagSkills">刷新 Skill</el-button>
        <el-button type="primary" @click="openSkillCreate">新建 Skill</el-button>
      </div>

      <el-table v-loading="adv.loading.value" :data="adv.ragSkills.value" row-key="skillId">
        <el-table-column prop="skillCode" label="Skill 编码" width="130" />
        <el-table-column prop="skillName" label="名称" min-width="150" />
        <el-table-column label="触发关键词" min-width="150">
          <template #default="{ row }">
            <el-tag v-for="word in row.triggerKeywords" :key="word" size="small" style="margin: 2px 4px 2px 0">
              {{ word }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="检索范围" min-width="200">
          <template #default="{ row }">
            <code class="adv-json">{{ prettyJson(row.ragScope) }}</code>
          </template>
        </el-table-column>
        <el-table-column prop="topK" label="topK" width="80" />
        <el-table-column label="minScore" width="100">
          <template #default="{ row }">
            <span>{{ row.minScore == null ? '—' : row.minScore }}</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100"><template #default="{ row }">{{ labelOf(row.status) }}</template></el-table-column>
        <el-table-column label="操作" width="90">
          <template #default="{ row }">
            <el-button link type="primary" @click="openSkillEdit(row)">编辑</el-button>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <!-- 楼层布局查看 -->
    <el-dialog v-model="floorViewOpen" title="楼层布局详情" width="600px">
      <template v-if="viewingFloor">
        <p>楼层：{{ viewingFloor.floorCode }}；版本：{{ viewingFloor.layoutVersion }}；状态：{{ viewingFloor.active ? '当前生效' : '历史版本' }}</p>
        <pre class="adv-pre">{{ prettyJson(viewingFloor.layout) }}</pre>
      </template>
    </el-dialog>

    <!-- 楼层布局编辑 -->
    <el-dialog v-model="floorDialogOpen" title="楼层 CAD 布局（保存新版本）" width="620px">
      <el-form label-position="top">
        <el-form-item label="楼层编码" required>
          <el-input v-model="floorForm.floorCode" maxlength="16" placeholder="例如 3F" />
        </el-form-item>
        <el-form-item label="布局 JSON 对象" required :error="floorJsonError">
          <el-input v-model="floorForm.layoutText" type="textarea" :rows="10" @blur="formatFloorJson" />
          <el-button size="small" style="margin-top: 8px" @click="formatFloorJson">格式化并校验</el-button>
        </el-form-item>
        <el-form-item label="保存后是否激活">
          <el-switch v-model="floorForm.active" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="floorDialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="adv.saving.value" :disabled="adv.saving.value" @click="submitFloor">
          保存新版本
        </el-button>
      </template>
    </el-dialog>

    <!-- 责任护士分区编辑 -->
    <el-dialog v-model="zoneDialogOpen" :title="zoneForm.zoneId ? '编辑责任护士分区' : '新建责任护士分区'" width="560px">
      <el-form label-position="top">
        <el-form-item label="分区编码" required>
          <el-input v-model="zoneForm.zoneCode" placeholder="如 A" />
        </el-form-item>
        <el-form-item label="分区名称" required>
          <el-input v-model="zoneForm.zoneName" placeholder="如 A 区" />
        </el-form-item>
        <el-form-item label="责任护士">
          <el-select v-model="zoneForm.primaryNurseId" filterable allow-create default-first-option clearable placeholder="可空；选择在岗住院护士" style="width: 100%">
            <el-option v-for="item in NURSE_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="允许高危患者独立主核">
          <el-switch v-model="zoneForm.allowSoloHighRisk" />
        </el-form-item>
        <el-form-item label="状态">
          <el-select v-model="zoneForm.status">
            <el-option v-for="item in ZONE_STATUSES" :key="item" :label="labelOf(item)" :value="item" />
          </el-select>
        </el-form-item>
        <el-form-item label="所辖病房 ID（英文逗号分隔）">
          <el-input v-model="zoneForm.roomIdsText" placeholder="例如 301, 302" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="zoneDialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="adv.saving.value" :disabled="adv.saving.value" @click="submitZone">
          保存分区
        </el-button>
      </template>
    </el-dialog>

    <!-- RAG 文档编辑 -->
    <el-dialog v-model="docDialogOpen" :title="docForm.docId ? '编辑 RAG 知识文档' : '新建 RAG 知识文档'" width="680px">
      <el-form label-position="top">
        <div class="adv-grid">
          <el-form-item label="文档编码" required><el-input v-model="docForm.docCode" /></el-form-item>
          <el-form-item label="标题" required><el-input v-model="docForm.docTitle" /></el-form-item>
          <el-form-item label="来源类型" required>
            <el-select v-model="docForm.sourceType">
              <el-option v-for="item in DOC_SOURCE_TYPES" :key="item" :label="labelOf(item)" :value="item" />
            </el-select>
          </el-form-item>
          <el-form-item label="版本" required><el-input v-model="docForm.version" /></el-form-item>
          <el-form-item label="权威分值（0～1）" required>
            <el-input-number v-model="docForm.authorityScore" :min="0" :max="1" :step="0.05" :precision="3" />
          </el-form-item>
          <el-form-item label="维护科室" required>
            <el-select v-model="docForm.ownerDept" filterable allow-create default-first-option placeholder="选择维护科室" style="width: 100%">
              <el-option v-for="item in DEPARTMENT_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
            </el-select>
          </el-form-item>
          <el-form-item label="受控文件 ID（仅填 fileId）">
            <el-input v-model="docForm.fileId" placeholder="正整数，可空" />
          </el-form-item>
          <el-form-item label="状态" required>
            <el-select v-model="docForm.status">
              <el-option v-for="item in DOC_STATUSES" :key="item" :label="labelOf(item)" :value="item" />
            </el-select>
          </el-form-item>
          <el-form-item label="适用科室">
            <el-select v-model="departmentScopeList" multiple filterable allow-create default-first-option placeholder="选择适用科室（可多选）" style="width: 100%">
              <el-option v-for="item in DEPARTMENT_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
            </el-select>
          </el-form-item>
          <el-form-item label="Chroma 集合"><el-input v-model="docForm.chromaCollection" /></el-form-item>
        </div>
        <el-form-item label="摘要" required>
          <el-input v-model="docForm.abstractText" type="textarea" :rows="3" maxlength="2000" />
        </el-form-item>
        <el-form-item label="ICD 编码（逗号分隔）">
          <el-input v-model="docForm.icdCodesText" placeholder="例如 I20.0, I25.1" />
        </el-form-item>
        <el-form-item label="风险标签（逗号分隔）">
          <el-input v-model="docForm.riskTagsText" placeholder="例如 抗栓, 出血风险" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="docDialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="adv.saving.value" :disabled="adv.saving.value" @click="submitDoc">
          保存文档
        </el-button>
      </template>
    </el-dialog>

    <!-- RAG Skill 编辑 -->
    <el-dialog v-model="skillDialogOpen" :title="skillForm.skillId ? '编辑 RAG Skill' : '新建 RAG Skill'" width="640px">
      <el-form label-position="top">
        <div class="adv-grid">
          <el-form-item label="Skill 编码" required><el-input v-model="skillForm.skillCode" /></el-form-item>
          <el-form-item label="名称" required><el-input v-model="skillForm.skillName" /></el-form-item>
          <el-form-item label="topK（1～50）">
            <el-input-number v-model="skillForm.topK" :min="1" :max="50" :step="1" />
          </el-form-item>
          <el-form-item label="minScore（0～1，可空）">
            <el-input-number v-model="skillForm.minScore" :min="0" :max="1" :step="0.05" :precision="3" :value-on-clear="null" />
          </el-form-item>
          <el-form-item label="状态" required>
            <el-select v-model="skillForm.status">
              <el-option v-for="item in SKILL_STATUSES" :key="item" :label="labelOf(item)" :value="item" />
            </el-select>
          </el-form-item>
        </div>
        <el-form-item label="触发关键词（逗号或换行分隔）" required>
          <el-input v-model="skillForm.triggerKeywordsText" type="textarea" :rows="2" placeholder="例如 冠脉, 抗栓" />
        </el-form-item>
        <el-form-item label="摘要" required>
          <el-input v-model="skillForm.abstractText" type="textarea" :rows="3" maxlength="1000" />
        </el-form-item>
        <el-form-item label="ragScope JSON（非空数组或对象）" required :error="skillScopeError">
          <el-input v-model="skillForm.ragScopeText" type="textarea" :rows="6" @blur="formatSkillScope" />
          <el-button size="small" style="margin-top: 8px" @click="formatSkillScope">格式化并校验</el-button>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="skillDialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="adv.saving.value" :disabled="adv.saving.value" @click="submitSkill">
          保存 Skill
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.adv-panel {
  display: block;
}

.adv-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 12px;
}

.adv-heading {
  margin: 0 0 10px;
  font-size: 16px;
}

.adv-json {
  display: inline-block;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12px;
  color: var(--muted);
}

.adv-muted {
  color: var(--muted);
  font-size: 12px;
}

.adv-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0 16px;
}

.adv-pre {
  padding: 12px;
  overflow: auto;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface);
  font-size: 12px;
}
</style>
