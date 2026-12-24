<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import AppShell from '@/components/AppShell.vue'
import CanvasBedMap, { type BedInfo } from '@/components/CanvasBedMap.vue'
import {
  canTransferToTargetBed,
  resolveBedBoardEncounterId,
  resolveBedBoardOperations,
} from '@/components/beds/bedBoardOperations'
import { useBedBoard } from '@/composables/useBedBoard'
import { useRolePermissions } from '@/composables/useRolePermissions'
import type { BedResource } from '@/api/config'
import { emptyWriteKey, resetWriteKey, stableWriteKey } from '@/utils/stableWriteKey'

const route = useRoute()
const board = useBedBoard()
const { canRecommendBed, canManageBed, canApproveOverflowBed } = useRolePermissions()
const statusFilter = ref('')
const selectedEncounterId = ref('')
const selectedBed = ref<BedResource | null>(null)
const releaseReason = ref('患者离床')
const transferReason = ref('')
const targetBedId = ref('')
const tempOpen = ref(false)
const tempRoomId = ref('')
const tempBedCode = ref('')
const tempReason = ref('')
const recommendKey = reactive(emptyWriteKey())
const assignKey = reactive(emptyWriteKey())
const releaseKey = reactive(emptyWriteKey())
const transferKey = reactive(emptyWriteKey())
const tempKey = reactive(emptyWriteKey())

const statusOptions = ['', 'AVAILABLE', 'RESERVED', 'OCCUPIED', 'CLEANING', 'MAINTENANCE']
const STATUS_LABELS: Record<string, string> = {
  AVAILABLE: '空床', RESERVED: '已预留', OCCUPIED: '占用中', CLEANING: '清洁中', MAINTENANCE: '维修中',
}
function bedPatient(bed: { currentEncounterId?: string | null }) {
  if (!bed.currentEncounterId) return ''
  const enc = board.encounters.value.find((e) => e.encounterId === bed.currentEncounterId)
  return enc ? `患者 ${enc.patientId} · ${enc.admissionDiagnosisName || ''}` : ''
}

const filteredBeds = computed(() => {
  if (!statusFilter.value) {
    return board.beds.value
  }
  return board.beds.value.filter((bed) => bed.status === statusFilter.value)
})

const selectedWard = computed(
  () => board.wards.value.find((ward) => ward.wardId === board.selectedWardId.value) ?? null,
)

const rooms = computed(() => {
  const groups = new Map<string, BedResource[]>()
  for (const bed of filteredBeds.value) {
    const key = bed.roomNo || bed.roomId
    const list = groups.get(key) ?? []
    list.push(bed)
    groups.set(key, list)
  }
  return [...groups.entries()]
})

const cadBeds = computed<BedInfo[]>(() =>
  board.beds.value.map((bed) => {
    const enc = board.encounters.value.find((e) => e.encounterId === bed.currentEncounterId)
    return {
      id: bed.bedId,
      wardName: selectedWard.value?.wardName || '',
      roomNo: bed.roomNo || bed.roomId,
      bedCode: bed.bedCode,
      bedType: bed.isAddedBed ? 'EXTRA' : 'FORMAL',
      roomType: '双人间',
      genderLimit: '不限',
      isolationLevel: '无',
      dailyFee: bed.dailyFee ?? 0,
      status: (bed.status as BedInfo['status']) || 'AVAILABLE',
      lockVersion: 1,
      patientName: enc ? `患者 ${enc.patientId}` : undefined,
      admissionNo: enc?.inpatientNo,
    }
  }),
)
const cadRecommended = computed(
  () => new Map(board.recommendations.value.map((r) => [r.bedId, { bedId: r.bedId, bedCode: r.bedCode, score: r.score }])),
)
function pickCadBed(bed: BedInfo) {
  const found = board.beds.value.find((b) => b.bedId === bed.id)
  if (found) pickBed(found)
}

const highlighted = computed(() => new Set(board.recommendations.value.map((item) => item.bedId)))
const selectedBedEncounter = computed(
  () => board.encounters.value.find((e) => e.encounterId === selectedBed.value?.currentEncounterId) ?? null,
)
const selectedEncounter = computed(
  () => board.encounters.value.find((item) => item.encounterId === selectedEncounterId.value) ?? null,
)
const bedOperations = computed(() => resolveBedBoardOperations(selectedBed.value, {
  canManageBed: canManageBed.value,
  canRecommendBed: canRecommendBed.value,
}))
const transferTargetOptions = computed(() => board.beds.value.filter((bed) =>
  canTransferToTargetBed(bed, selectedBed.value?.bedId)))

watch(() => board.beds.value, (beds) => {
  const current = selectedBed.value
  if (!current) {
    return
  }
  const fresh = beds.find((bed) => bed.bedId === current.bedId) ?? null
  selectedBed.value = fresh
  if (fresh?.currentEncounterId) {
    selectedEncounterId.value = fresh.currentEncounterId
  } else if (fresh && fresh.status !== 'AVAILABLE') {
    selectedEncounterId.value = ''
  }
  if (!fresh) {
    targetBedId.value = ''
  }
})

onMounted(async () => {
  try {
    await board.loadWards()
    const preset = typeof route.query.encounterId === 'string' ? route.query.encounterId : ''
    selectedEncounterId.value = preset
    if (board.wards.value[0]) {
      await board.selectWard(board.wards.value[0].wardId)
    }
    await board.loadEncounters()
    if (preset) {
      selectedEncounterId.value = resolveBedBoardEncounterId(board.beds.value, board.encounters.value, preset)
      if (selectedEncounterId.value) {
        const matched = board.beds.value.find((b) => b.currentEncounterId === selectedEncounterId.value)
        if (matched) {
          pickBed(matched)
        }
      }
    }
  } catch {
    ElMessage.error(board.errorMessage.value || '床位看板加载失败')
  }
})

// 已在 /beds 时 AI navigate 仅改变 query 不会重挂载：监听 encounterId 变化切换占用床位/待分床患者，无效/清空时回退当前/首个患者
watch(() => route.query.encounterId, (value) => {
  if (!board.beds.value.length && !board.encounters.value.length) {
    return
  }
  const preferred = typeof value === 'string' ? value : ''
  const target = resolveBedBoardEncounterId(
    board.beds.value,
    board.encounters.value,
    preferred,
    selectedEncounterId.value,
  )
  if (!target) {
    selectedEncounterId.value = ''
    selectedBed.value = null
    targetBedId.value = ''
    return
  }
  const matched = board.beds.value.find((b) => b.currentEncounterId === target)
  if (target === selectedEncounterId.value) {
    if (matched && selectedBed.value?.bedId !== matched.bedId) {
      pickBed(matched)
    }
    return
  }
  if (matched) {
    pickBed(matched)
  } else {
    selectedEncounterId.value = target
    selectedBed.value = null
    targetBedId.value = ''
  }
})

async function changeWard(wardId: string) {
  try {
    await board.selectWard(wardId)
    await board.loadEncounters()
  } catch {
    ElMessage.error(board.errorMessage.value || '病区床位加载失败')
  }
}

function pickBed(bed: BedResource) {
  selectedBed.value = bed
  targetBedId.value = bed.bedId
  if (bed.currentEncounterId) {
    selectedEncounterId.value = bed.currentEncounterId
  } else if (bed.status !== 'AVAILABLE') {
    selectedEncounterId.value = ''
  }
}

function requireText(value: string, label: string, max = 500): string | null {
  const text = value.trim()
  if (!text) {
    ElMessage.warning(`请填写${label}`)
    return null
  }
  if (text.length > max) {
    ElMessage.warning(`${label}不能超过 ${max} 字`)
    return null
  }
  return text
}

async function refreshAfterConflict() {
  if (board.lastErrorCode.value !== 50006 || !board.selectedWardId.value) {
    return
  }
  await board.selectWard(board.selectedWardId.value).catch(() => undefined)
  await board.loadEncounters().catch(() => undefined)
}

async function recommend() {
  if (!selectedEncounterId.value) {
    ElMessage.warning('请先选择待分床患者')
    return
  }
  const key = stableWriteKey(recommendKey, { encounterId: selectedEncounterId.value })
  try {
    await board.runRecommend(selectedEncounterId.value, {}, key)
    resetWriteKey(recommendKey)
  } catch {
    ElMessage.error(board.errorMessage.value || '推荐失败')
  }
}

async function assign() {
  if (!selectedEncounterId.value) {
    ElMessage.warning('请先选择待分床患者')
    return
  }
  if (!selectedBed.value) {
    ElMessage.warning('请先选择床位')
    return
  }
  if (!bedOperations.value.canOccupy) {
    ElMessage.warning(bedOperations.value.hint)
    return
  }
  const payload = {
    encounterId: selectedEncounterId.value,
    bedId: selectedBed.value.bedId,
    assignmentType: 'ADMISSION',
  }
  const key = stableWriteKey(assignKey, payload)
  try {
    await board.assignBedToEncounter(selectedEncounterId.value, {
      bedId: payload.bedId,
      assignmentType: payload.assignmentType,
    }, key)
    resetWriteKey(assignKey)
    ElMessage.success('已占床')
  } catch {
    ElMessage.error(board.errorMessage.value || '占床失败')
    await refreshAfterConflict()
  }
}

async function release() {
  if (!bedOperations.value.canRelease) {
    ElMessage.warning(bedOperations.value.hint)
    return
  }
  const bedEncounterId = selectedBed.value?.currentEncounterId ?? ''
  if (!bedEncounterId || selectedEncounterId.value !== bedEncounterId) {
    ElMessage.warning('当前床位缺少有效的占用患者信息，请重新选择床位')
    return
  }
  const reason = requireText(releaseReason.value, '释放原因')
  if (!reason) {
    return
  }
  const key = stableWriteKey(releaseKey, {
    encounterId: bedEncounterId,
    bedId: selectedBed.value?.bedId ?? '',
    reason,
  })
  try {
    await board.releaseEncounterBed(bedEncounterId, reason, selectedBed.value?.bedId, key)
    resetWriteKey(releaseKey)
    ElMessage.success('已释放')
  } catch {
    ElMessage.error(board.errorMessage.value || '释放失败')
  }
}

async function transfer() {
  if (!selectedEncounter.value) {
    ElMessage.warning('请先选择患者')
    return
  }
  if (!bedOperations.value.canTransfer) {
    ElMessage.warning(bedOperations.value.hint)
    return
  }
  const targetBed = board.beds.value.find((bed) => bed.bedId === targetBedId.value) ?? null
  if (!canTransferToTargetBed(targetBed, selectedBed.value?.bedId)) {
    ElMessage.warning('请选择空床作为转床目标')
    return
  }
  const reason = requireText(transferReason.value, '转床原因')
  if (!reason) {
    return
  }
  const payload = {
    targetDepartmentId: selectedWard.value?.departmentId,
    targetWardId: board.selectedWardId.value || undefined,
    targetBedId: targetBedId.value,
    reason,
    version: selectedEncounter.value.version,
  }
  const key = stableWriteKey(transferKey, { encounterId: selectedEncounter.value.encounterId, ...payload })
  try {
    await board.transferBed(selectedEncounter.value.encounterId, payload, key)
    resetWriteKey(transferKey)
    ElMessage.success('已转床')
  } catch {
    ElMessage.error(board.errorMessage.value || '转床失败')
    await refreshAfterConflict()
  }
}

async function createTemp() {
  const roomId = requireText(tempRoomId.value, '病房编号', 32)
  const bedCode = requireText(tempBedCode.value, '床位号', 32)
  const reason = requireText(tempReason.value, '加床原因')
  if (!roomId || !bedCode || !reason) {
    return
  }
  const payload = { roomId, bedCode, reason }
  const key = stableWriteKey(tempKey, { wardId: board.selectedWardId.value, ...payload })
  try {
    await board.createTempBed(payload, key)
    resetWriteKey(tempKey)
    tempOpen.value = false
    ElMessage.success('临时加床已创建')
  } catch {
    ElMessage.error(board.errorMessage.value || '加床失败')
  }
}
</script>

<template>
  <AppShell title="病区床位看板">
    <div class="layout">
      <section>
        <div class="toolbar">
          <el-select :model-value="board.selectedWardId.value" placeholder="选择病区" @change="changeWard">
            <el-option v-for="ward in board.wards.value" :key="ward.wardId" :label="ward.wardName" :value="ward.wardId" />
          </el-select>
          <el-radio-group v-model="statusFilter">
            <el-radio-button v-for="item in statusOptions" :key="item || 'all'" :value="item">{{ item ? STATUS_LABELS[item] : '全部' }}</el-radio-button>
          </el-radio-group>
          <el-button v-if="canManageBed" :disabled="board.saving.value" @click="tempOpen = true">临时加床</el-button>
        </div>
        <p class="summary">
          共 {{ board.beds.value.length }} 张床 ·
          空床 {{ board.beds.value.filter(b => b.status === 'AVAILABLE').length }} ·
          占用 {{ board.beds.value.filter(b => b.status === 'OCCUPIED').length }}
          <span v-if="!canManageBed">（分床/转床由护士长操作，医生可查看与推荐空床）</span>
        </p>
        <p v-if="board.errorMessage.value" class="error">{{ board.errorMessage.value }}</p>
        <div class="canvas-shell">
          <CanvasBedMap
            floor="3F"
            :ward-name="selectedWard?.wardName || ''"
            :beds="cadBeds"
            :active-filter="statusFilter || 'ALL'"
            :selected-bed-id="selectedBed?.bedId"
            :ai-recommended-map="cadRecommended"
            :critical-bed-nos="new Set()"
            :allergy-bed-nos="new Set()"
            @select-bed="pickCadBed"
          />
        </div>
      </section>
      <aside class="panel">
        <template v-if="selectedBed">
          <h3>{{ selectedBed.bedCode }} 床</h3>
          <el-descriptions :column="1" border size="small" class="bed-detail">
            <el-descriptions-item label="状态">{{ STATUS_LABELS[selectedBed.status] || selectedBed.status }}</el-descriptions-item>
            <el-descriptions-item label="病房">{{ selectedBed.roomNo || selectedBed.roomId }}</el-descriptions-item>
            <el-descriptions-item label="床型">{{ selectedBed.isAddedBed ? '临时加床' : '正式床' }}</el-descriptions-item>
            <el-descriptions-item v-if="selectedBed.dailyFee" label="日费用">¥{{ selectedBed.dailyFee }}</el-descriptions-item>
            <el-descriptions-item v-if="selectedBed.isLocked" label="锁床">{{ selectedBed.lockReason || '已锁定' }}</el-descriptions-item>
            <template v-if="selectedBedEncounter">
              <el-descriptions-item label="患者">{{ selectedBedEncounter.patientId }}</el-descriptions-item>
              <el-descriptions-item label="住院号">{{ selectedBedEncounter.inpatientNo }}</el-descriptions-item>
              <el-descriptions-item label="诊断">{{ selectedBedEncounter.admissionDiagnosisName || '—' }}</el-descriptions-item>
              <el-descriptions-item label="责任医生">{{ selectedBedEncounter.attendingDoctorId || '未分配' }}</el-descriptions-item>
              <el-descriptions-item label="住院医师">{{ selectedBedEncounter.residentDoctorId || '未分配' }}</el-descriptions-item>
              <el-descriptions-item label="责任护士">{{ selectedBedEncounter.primaryNurseId || '未分配' }}</el-descriptions-item>
              <el-descriptions-item label="入院时间">{{ selectedBedEncounter.admissionTime?.replace('T', ' ').slice(0, 16) || '—' }}</el-descriptions-item>
              <el-descriptions-item label="预计出院">{{ selectedBedEncounter.expectedDischargeDate || '—' }}</el-descriptions-item>
            </template>
            <el-descriptions-item v-else label="占用">无患者</el-descriptions-item>
          </el-descriptions>
        </template>
        <h3>操作</h3>
        <p class="state-hint" :class="`phase-${bedOperations.phase.toLowerCase()}`">{{ bedOperations.hint }}</p>
        <template v-if="!selectedBed || selectedBed.status === 'AVAILABLE'">
          <el-select v-model="selectedEncounterId" placeholder="待分床 / 在院患者" filterable>
            <el-option
              v-for="item in board.encounters.value"
              :key="item.encounterId"
              :label="`${item.inpatientNo} · 患者 ${item.patientId}`"
              :value="item.encounterId"
            />
          </el-select>
          <el-button
            v-if="bedOperations.canRecommend"
            :loading="board.saving.value"
            :disabled="board.saving.value"
            @click="recommend"
          >规则推荐空床</el-button>
        </template>
        <el-button
          v-if="bedOperations.canOccupy"
          type="primary"
          :loading="board.saving.value"
          :disabled="board.saving.value"
          @click="assign"
        >确认占床</el-button>
        <template v-if="bedOperations.canRelease">
          <template v-if="selectedBed?.currentEncounterId">
            <el-input v-model="releaseReason" placeholder="释放原因" />
            <el-button :loading="board.saving.value" :disabled="board.saving.value" @click="release">释放床位</el-button>
          </template>
          <p v-else class="hint">当前床位缺少占用患者信息，暂不可释放</p>
        </template>
        <template v-if="bedOperations.canTransfer">
          <el-select v-model="targetBedId" filterable placeholder="目标空床（仅空床可转入）">
            <el-option v-if="targetBedId && !transferTargetOptions.some((bed) => bed.bedId === targetBedId)" :label="'请选择目标空床'" :value="targetBedId" disabled />
            <el-option v-for="bed in transferTargetOptions" :key="bed.bedId" :label="`${bed.bedCode} · ${STATUS_LABELS[bed.status] || bed.status}`" :value="bed.bedId" />
          </el-select>
          <p v-if="transferTargetOptions.length === 0" class="hint">当前病区暂无可转入的空床</p>
          <el-input v-model="transferReason" placeholder="转床原因" />
          <el-button type="primary" plain :loading="board.saving.value" :disabled="board.saving.value" @click="transfer">转床</el-button>
        </template>
        <p class="hint">抢床冲突会提示并刷新当前病区。</p>
      </aside>
    </div>
    <el-dialog v-model="tempOpen" title="临时加床" width="420px">
      <p class="hint">超过病区临时加床上限时，只有主任医师可以二次审批。</p>
      <p v-if="!canApproveOverflowBed" class="hint">当前角色不能审批超上限加床。</p>
      <el-input v-model="tempRoomId" placeholder="病房编号" />
      <el-input v-model="tempBedCode" placeholder="床位号" />
      <el-input v-model="tempReason" placeholder="加床原因" />
      <template #footer>
        <el-button
          type="primary"
          :loading="board.saving.value"
          :disabled="board.saving.value"
          @click="createTemp"
        >创建</el-button>
      </template>
    </el-dialog>
  </AppShell>
</template>

<style scoped>
.bed-detail { width: 100%; }
.layout {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 280px;
  gap: 16px;
  align-items: start;
}

.layout > section {
  min-width: 0;
}

.toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding: 10px 12px;
  margin-bottom: 10px;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-sm);
}

.canvas-shell {
  overflow: hidden;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-sm);
}

.panel {
  display: flex;
  flex-wrap: wrap;
  align-content: flex-start;
  gap: 8px;
  padding: 14px;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-sm);
}

.summary { color: var(--muted); font-size: 13px; margin: 0 0 10px; padding: 0 2px; }
.state-hint {
  width: 100%;
  margin: 0;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--fg-soft);
  color: var(--muted);
  font-size: 12px;
  line-height: 1.5;
}
.state-hint.phase-empty {
  border-color: color-mix(in oklch, var(--success) 30%, var(--border));
  background: var(--success-soft);
  color: var(--success);
}
.state-hint.phase-occupied,
.state-hint.phase-reserved {
  border-color: color-mix(in oklch, var(--accent) 30%, var(--border));
  background: var(--accent-soft);
  color: var(--accent);
}
.state-hint.phase-cleaning,
.state-hint.phase-maintenance,
.state-hint.phase-locked {
  border-color: color-mix(in oklch, var(--warning) 30%, var(--border));
  background: var(--warning-soft);
  color: var(--warning);
}
.state-hint.phase-unavailable,
.state-hint.phase-unselected {
  background: var(--fg-soft);
  color: var(--muted);
}
.bed--available { border-color: #67c23a; background: #f0f9eb; }
.bed--occupied { border-color: #f56c6c; background: #fef0f0; }
.bed--reserved { border-color: #e6a23c; background: #fdf6ec; }
.bed--cleaning, .bed--maintenance { border-color: #909399; background: #f4f4f5; }
.rooms {
  display: flex;
  flex-direction: column;
  gap: 12px;
  margin-top: 12px;
}

.grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(120px, 1fr));
  gap: 8px;
}

.bed {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 10px;
  text-align: left;
  background: var(--surface);
  border: 1px solid var(--border);
}

.bed--hot {
  border-color: var(--accent, #0b6);
}

.bed--on {
  outline: 2px solid var(--accent, #0b6);
}

.hint,
.error {
  font-size: 12px;
}

.error {
  color: var(--danger);
}

@media (max-width: 900px) {
  .bed-detail { width: 100%; }
.layout {
    grid-template-columns: 1fr;
  }
}
</style>
