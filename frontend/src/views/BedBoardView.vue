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
import {
  addBedOptionFeeHint,
  standardFeeForRoom,
  tempBedFeeHint,
  useBedBoard,
  type AddBedOptionFee,
} from '@/composables/useBedBoard'
import { useRolePermissions } from '@/composables/useRolePermissions'
import type { BedResource } from '@/api/config'
import type { TransferAddBedOption, TransferCandidate } from '@/api/beds'
import {
  addBedOptionDisabledHint,
  doctorTitleLabel,
  formatDailyFee,
  formatFeeDelta,
  isAddBedOptionDisabled,
  transferEngineLabel,
  transferScopeLabel,
} from '@/components/beds/transferRecommendation'
import { bedStatusLabel, displayName, fmtDateTime, labelOf, nameWithId } from '@/utils/labels'
import { naturalCompare } from '@/utils/listOrdering'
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
const tempDailyFee = ref<number | null>(null)
const recommendKey = reactive(emptyWriteKey())
const assignKey = reactive(emptyWriteKey())
const releaseKey = reactive(emptyWriteKey())
const transferKey = reactive(emptyWriteKey())
const tempKey = reactive(emptyWriteKey())
// 调配建议弹窗状态
const transferRecOpen = ref(false)
const transferRecLoading = ref(false)
const transferRecError = ref('')
const preferCostEfficient = ref(false)
const selectedCandidateBedId = ref('')
const expandedDoctorBedId = ref('')
const selectedDoctorId = ref('')
const transferRecReason = ref('')
const selectedAddBedKey = ref('')
const addBedCode = ref('')
const addBedReason = ref('')
const addBedDailyFee = ref<number | null>(null)
// 加床已创建但转入失败时复用已建临时床，避免重试重复建床
const createdAddBed = ref<{ fingerprint: string; bedId: string } | null>(null)
const transferRecKey = reactive(emptyWriteKey())
const confirmTransferKey = reactive(emptyWriteKey())
const addBedCreateKey = reactive(emptyWriteKey())
const addBedTransferKey = reactive(emptyWriteKey())

const statusOptions = ['', 'AVAILABLE', 'RESERVED', 'OCCUPIED', 'CLEANING', 'MAINTENANCE']
// 床位状态文案全站统一走 bedStatusLabel（空闲/已预约/已占用/清洁中/维护中）
function bedPatient(bed: { currentEncounterId?: string | null }) {
  if (!bed.currentEncounterId) return ''
  const enc = board.encounters.value.find((e) => e.encounterId === bed.currentEncounterId)
  return enc ? `${displayName(enc.patientName)} · ${enc.admissionDiagnosisName || ''}` : ''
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

// 病房选择器：当前病区床位去重病房，显示房号、提交病房编号
const roomOptions = computed(() => {
  const map = new Map<string, string>()
  for (const bed of board.beds.value) {
    if (bed.roomId) map.set(String(bed.roomId), `${bed.roomNo || bed.roomId} 房`)
  }
  return [...map.entries()].map(([value, label]) => ({ value, label }))
})
const rooms = computed(() => {
  const groups = new Map<string, BedResource[]>()
  for (const bed of filteredBeds.value) {
    const key = bed.roomNo || bed.roomId
    const list = groups.get(key) ?? []
    list.push(bed)
    groups.set(key, list)
  }
  // 房号/床号自然序（2 房在 10 房前、2 床在 10 床前），不依赖后端返回序
  return [...groups.entries()]
    .map(([roomNo, beds]) => [roomNo, [...beds].sort((a, b) => naturalCompare(a.bedCode, b.bedCode))] as const)
    .sort((a, b) => naturalCompare(a[0], b[0]))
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
      patientName: enc ? displayName(enc.patientName) : undefined,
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
const occupiedBedSelected = computed(() =>
  selectedBed.value?.status === 'OCCUPIED' && Boolean(selectedBed.value?.currentEncounterId))
const canOpenTransferRecommend = computed(() => occupiedBedSelected.value && canManageBed.value)
const currentWardFull = computed(() =>
  board.beds.value.length > 0 && !board.beds.value.some((bed) => bed.status === 'AVAILABLE'))
const transferRecommendation = computed(() => board.transferRecommendation.value)
const selectedCandidate = computed<TransferCandidate | null>(() =>
  transferRecommendation.value?.candidates.find((item) => item.bedId === selectedCandidateBedId.value) ?? null)
const addBedKeyOf = (option: TransferAddBedOption) => `${option.wardId}:${option.roomId}`
const selectedAddBedOption = computed<TransferAddBedOption | null>(() =>
  transferRecommendation.value?.addBedOptions.find((item) => addBedKeyOf(item) === selectedAddBedKey.value) ?? null)
const canConfirmTransfer = computed(() =>
  Boolean(selectedCandidate.value) && Boolean(transferRecReason.value.trim()) && !board.saving.value)
const canExecuteAddBed = computed(() => {
  const option = selectedAddBedOption.value
  if (!option || isAddBedOptionDisabled(option, canApproveOverflowBed.value)) return false
  return Boolean(addBedCode.value.trim()) && Boolean(addBedReason.value.trim()) && !board.saving.value
})
// 临时加床日费提示：拟收日费与该病房标准床差价，未填提示回退标准价。
const tempFeeHint = computed(() =>
  tempBedFeeHint(tempDailyFee.value, standardFeeForRoom(board.beds.value, tempRoomId.value.trim())))
const addBedFeeHint = computed(() => {
  const option = selectedAddBedOption.value
  if (!option) return ''
  return addBedOptionFeeHint(
    option as AddBedOptionFee,
    addBedDailyFee.value,
    transferRecommendation.value?.currentDailyFee ?? selectedBed.value?.dailyFee ?? null,
  )
})
/** 加床方案卡片日费行：后端透出拟收日费时展示与标准床差价。 */
function optionFeeText(option: TransferAddBedOption): string | null {
  const fee = option as AddBedOptionFee
  if (fee.estimatedDailyFee == null && fee.standardDailyFee == null) return null
  return addBedOptionFeeHint(fee, null, transferRecommendation.value?.currentDailyFee ?? null)
}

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
  // 切病区先清旧病区患者/床位选择，避免下拉选中态显示旧 encounterId
  selectedEncounterId.value = ''
  selectedBed.value = null
  targetBedId.value = ''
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
  const roomId = requireText(tempRoomId.value, '病房', 32)
  const bedCode = requireText(tempBedCode.value, '床位号', 32)
  const reason = requireText(tempReason.value, '加床原因')
  if (!roomId || !bedCode || !reason) {
    return
  }
  const payload = {
    roomId,
    bedCode,
    reason,
    ...(tempDailyFee.value != null ? { dailyFee: tempDailyFee.value } : {}),
  }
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

async function fetchTransferRecommend() {
  const encounterId = selectedBed.value?.currentEncounterId ?? ''
  if (!encounterId) {
    transferRecError.value = '当前床位缺少占用患者信息，请重新选择床位'
    return
  }
  const body = { preferCostEfficient: preferCostEfficient.value, includeAddBed: true }
  const key = stableWriteKey(transferRecKey, { encounterId, ...body })
  transferRecLoading.value = true
  transferRecError.value = ''
  try {
    const result = await board.runTransferRecommend(encounterId, body, key)
    resetWriteKey(transferRecKey)
    // 刷新后旧选择可能已失效：候选不在新列表中则清空选择与医生转交
    if (!result.candidates.some((item) => item.bedId === selectedCandidateBedId.value)) {
      selectedCandidateBedId.value = ''
      selectedDoctorId.value = ''
      expandedDoctorBedId.value = ''
    }
    if (!result.addBedOptions.some((item) => addBedKeyOf(item) === selectedAddBedKey.value)) {
      selectedAddBedKey.value = ''
    }
  } catch {
    transferRecError.value = board.errorMessage.value || '调配建议获取失败'
  } finally {
    transferRecLoading.value = false
  }
}

async function openTransferRecommend() {
  if (!canOpenTransferRecommend.value) {
    return
  }
  selectedCandidateBedId.value = ''
  expandedDoctorBedId.value = ''
  selectedDoctorId.value = ''
  transferRecReason.value = ''
  selectedAddBedKey.value = ''
  addBedCode.value = ''
  addBedReason.value = ''
  addBedDailyFee.value = null
  createdAddBed.value = null
  transferRecOpen.value = true
  await fetchTransferRecommend()
}

function pickCandidate(candidate: TransferCandidate) {
  if (selectedCandidateBedId.value !== candidate.bedId) {
    selectedCandidateBedId.value = candidate.bedId
    selectedDoctorId.value = ''
    // 收起其他候选的医生列表，避免把旧候选的医生误带到新候选调配
    if (expandedDoctorBedId.value !== candidate.bedId) {
      expandedDoctorBedId.value = ''
    }
  }
}

function toggleDoctorCandidates(candidate: TransferCandidate) {
  pickCandidate(candidate)
  expandedDoctorBedId.value = expandedDoctorBedId.value === candidate.bedId ? '' : candidate.bedId
}

function transferEncounterVersion(): number | null {
  const encounter = selectedBedEncounter.value ?? selectedEncounter.value
  if (!encounter || encounter.encounterId !== selectedBed.value?.currentEncounterId) {
    ElMessage.warning('患者信息已变化，请关闭弹窗刷新后重试')
    return null
  }
  return encounter.version
}

async function handleTransferConflict() {
  if (board.lastErrorCode.value !== 50006) {
    return false
  }
  await refreshAfterConflict()
  selectedCandidateBedId.value = ''
  selectedDoctorId.value = ''
  await fetchTransferRecommend()
  return true
}

async function confirmTransferCandidate() {
  const candidate = selectedCandidate.value
  const encounterId = selectedBed.value?.currentEncounterId ?? ''
  if (!candidate || !encounterId) {
    ElMessage.warning('请先选择调配目标床位')
    return
  }
  const reason = requireText(transferRecReason.value, '调配原因')
  const version = transferEncounterVersion()
  if (!reason || version == null) {
    return
  }
  const payload = {
    targetDepartmentId: candidate.departmentId,
    targetWardId: candidate.wardId,
    targetBedId: candidate.bedId,
    reason,
    version,
    targetAttendingDoctorId: selectedDoctorId.value || undefined,
    recommendationId: transferRecommendation.value?.recommendationId,
  }
  const key = stableWriteKey(confirmTransferKey, { encounterId, ...payload })
  try {
    await board.confirmTransfer(encounterId, payload, key)
    resetWriteKey(confirmTransferKey)
    transferRecOpen.value = false
    ElMessage.success(`调配完成：已转入 ${candidate.wardName} ${candidate.bedCode} 床`)
  } catch {
    const conflict = await handleTransferConflict()
    ElMessage.error(conflict
      ? '床位状态已变化，已刷新调配建议，请重新选择'
      : board.errorMessage.value || '调配失败')
  }
}

async function executeAddBedTransfer() {
  const option = selectedAddBedOption.value
  const encounterId = selectedBed.value?.currentEncounterId ?? ''
  if (!option || !encounterId) {
    ElMessage.warning('请先选择可加床的病房')
    return
  }
  if (isAddBedOptionDisabled(option, canApproveOverflowBed.value)) {
    ElMessage.warning(addBedOptionDisabledHint(option, canApproveOverflowBed.value))
    return
  }
  const bedCode = requireText(addBedCode.value, '床位号', 32)
  const reason = requireText(addBedReason.value, '加床原因')
  const version = transferEncounterVersion()
  if (!bedCode || !reason || version == null) {
    return
  }
  const createPayload = {
    roomId: option.roomId,
    bedCode,
    reason,
    ...(addBedDailyFee.value != null ? { dailyFee: addBedDailyFee.value } : {}),
  }
  const fingerprint = JSON.stringify({ wardId: option.wardId, ...createPayload })
  try {
    let targetBedId = createdAddBed.value?.fingerprint === fingerprint
      ? createdAddBed.value.bedId
      : ''
    if (!targetBedId) {
      const createKey = stableWriteKey(addBedCreateKey, { wardId: option.wardId, ...createPayload })
      const created = await board.createTempBedInWard(option.wardId, createPayload, createKey)
      resetWriteKey(addBedCreateKey)
      targetBedId = created.bedId
      createdAddBed.value = { fingerprint, bedId: targetBedId }
    }
    const payload = {
      targetDepartmentId: option.departmentId,
      targetWardId: option.wardId,
      targetBedId,
      reason: transferRecReason.value.trim() || reason,
      version,
      recommendationId: transferRecommendation.value?.recommendationId,
    }
    const transferKeyValue = stableWriteKey(addBedTransferKey, { encounterId, ...payload })
    await board.confirmTransfer(encounterId, payload, transferKeyValue)
    resetWriteKey(addBedTransferKey)
    createdAddBed.value = null
    transferRecOpen.value = false
    ElMessage.success(`加床调配完成：已转入 ${option.wardName} ${bedCode} 床`)
  } catch {
    const conflict = await handleTransferConflict()
    ElMessage.error(conflict
      ? '床位状态已变化，已刷新调配建议，请重新选择'
      : board.errorMessage.value || '加床调配失败')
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
            <el-radio-button v-for="item in statusOptions" :key="item || 'all'" :value="item">{{ item ? bedStatusLabel(item) : '全部' }}</el-radio-button>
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
            <el-descriptions-item label="状态">{{ bedStatusLabel(selectedBed.status) }}</el-descriptions-item>
            <el-descriptions-item label="病房">{{ selectedBed.roomNo || selectedBed.roomId }}</el-descriptions-item>
            <el-descriptions-item label="床型">{{ selectedBed.isAddedBed ? '临时加床' : '正式床' }}</el-descriptions-item>
            <el-descriptions-item v-if="selectedBed.dailyFee != null" :label="selectedBed.isAddedBed ? '临时床日费' : '日费用'">¥{{ selectedBed.dailyFee }}/日</el-descriptions-item>
            <el-descriptions-item v-if="selectedBed.isLocked" label="锁床">{{ selectedBed.lockReason || '已锁定' }}</el-descriptions-item>
            <template v-if="selectedBedEncounter">
              <el-descriptions-item label="患者">{{ nameWithId(selectedBedEncounter.patientName, selectedBedEncounter.patientId) }}</el-descriptions-item>
              <el-descriptions-item label="住院号">{{ selectedBedEncounter.inpatientNo }}</el-descriptions-item>
              <el-descriptions-item label="诊断">{{ selectedBedEncounter.admissionDiagnosisName || '—' }}</el-descriptions-item>
              <el-descriptions-item label="责任医生">{{ selectedBedEncounter.attendingDoctorId ? nameWithId(selectedBedEncounter.attendingDoctorName, selectedBedEncounter.attendingDoctorId) : '未分配' }}</el-descriptions-item>
              <el-descriptions-item label="住院医师">{{ selectedBedEncounter.residentDoctorId ? nameWithId(selectedBedEncounter.residentDoctorName, selectedBedEncounter.residentDoctorId) : '未分配' }}</el-descriptions-item>
              <el-descriptions-item label="责任护士">{{ selectedBedEncounter.primaryNurseId ? nameWithId(selectedBedEncounter.primaryNurseName, selectedBedEncounter.primaryNurseId) : '未分配' }}</el-descriptions-item>
              <el-descriptions-item label="入院时间">{{ fmtDateTime(selectedBedEncounter.admissionTime) }}</el-descriptions-item>
              <el-descriptions-item label="预计出院">{{ selectedBedEncounter.expectedDischargeDate || '—' }}</el-descriptions-item>
            </template>
            <el-descriptions-item v-else label="占用">无患者</el-descriptions-item>
          </el-descriptions>
        </template>
        <h3>操作</h3>
        <p class="state-hint" :class="`phase-${bedOperations.phase.toLowerCase()}`">{{ bedOperations.hint }}</p>
        <template v-if="canOpenTransferRecommend">
          <el-alert
            v-if="currentWardFull"
            type="warning"
            show-icon
            :closable="false"
            title="当前病区已无空床，可查看跨病区调配与加床建议"
            class="full-ward-alert"
          />
          <el-button
            :type="currentWardFull ? 'primary' : 'default'"
            :plain="!currentWardFull"
            :loading="transferRecLoading"
            :disabled="board.saving.value"
            class="transfer-rec-button"
            @click="openTransferRecommend"
          >调配建议</el-button>
        </template>
        <template v-if="!selectedBed || selectedBed.status === 'AVAILABLE'">
          <el-select v-model="selectedEncounterId" placeholder="待分床 / 在院患者" filterable>
            <el-option v-if="selectedEncounterId && !board.encounters.value.some((item) => item.encounterId === selectedEncounterId)" label="请选择患者" :value="selectedEncounterId" disabled />
            <el-option
              v-for="item in board.encounters.value"
              :key="item.encounterId"
              :label="`${item.inpatientNo} · ${displayName(item.patientName)}（患者编号 ${item.patientId}）`"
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
            <el-option v-for="bed in transferTargetOptions" :key="bed.bedId" :label="`${bed.bedCode} · ${bedStatusLabel(bed.status)}`" :value="bed.bedId" />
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
      <el-select v-model="tempRoomId" filterable placeholder="选择病房" style="width: 100%">
        <el-option v-for="item in roomOptions" :key="item.value" :label="item.label" :value="item.value" />
      </el-select>
      <el-input v-model="tempBedCode" placeholder="床位号" />
      <el-input v-model="tempReason" placeholder="加床原因" />
      <el-input-number
        v-model="tempDailyFee"
        :min="0"
        :precision="2"
        :controls="false"
        placeholder="临时床日费（元/日，可空）"
        style="width: 100%"
      />
      <p class="hint">{{ tempFeeHint }}</p>
      <template #footer>
        <el-button
          type="primary"
          :loading="board.saving.value"
          :disabled="board.saving.value"
          @click="createTemp"
        >创建</el-button>
      </template>
    </el-dialog>
    <el-dialog v-model="transferRecOpen" title="调配建议" width="min(920px, 94vw)" class="transfer-rec-dialog">
      <div class="transfer-rec-head">
        <div class="transfer-rec-current">
          <span>当前病区：{{ transferRecommendation?.currentWardName || selectedWard?.wardName || '—' }}</span>
          <span>当前日费：{{ formatDailyFee(transferRecommendation?.currentDailyFee ?? selectedBed?.dailyFee) }}</span>
          <span v-if="transferRecommendation && transferRecommendation.engine !== 'NONE'">排序来源：{{ transferEngineLabel(transferRecommendation.engine) }}</span>
          <span v-if="transferRecommendation?.expiresAt">建议有效期至 {{ fmtDateTime(transferRecommendation.expiresAt) }}</span>
        </div>
        <label class="cost-switch">
          <span>费用优先</span>
          <el-switch v-model="preferCostEfficient" :disabled="transferRecLoading" @change="fetchTransferRecommend" />
        </label>
      </div>
      <p v-if="transferRecLoading" class="hint">正在生成调配建议，请稍候…</p>
      <el-alert
        v-else-if="transferRecError"
        type="error"
        show-icon
        :closable="false"
        :title="`调配建议获取失败：${transferRecError}`"
      >
        <template #default>
          <el-button size="small" @click="fetchTransferRecommend">重试</el-button>
        </template>
      </el-alert>
      <template v-else-if="transferRecommendation">
        <div v-if="transferRecommendation.candidates.length" class="candidate-list">
          <article
            v-for="candidate in transferRecommendation.candidates"
            :key="candidate.bedId"
            class="candidate-card"
            :class="{ active: selectedCandidateBedId === candidate.bedId }"
            @click="pickCandidate(candidate)"
          >
            <div class="candidate-top">
              <span class="candidate-rank">推荐 {{ candidate.rank }}</span>
              <strong>{{ candidate.bedCode }} 床 · {{ candidate.wardName }} · {{ candidate.roomNo }} 房</strong>
              <el-tag size="small" :type="candidate.sameWard ? 'success' : candidate.sameDepartment ? 'primary' : 'warning'">
                {{ transferScopeLabel(candidate) }}
              </el-tag>
              <el-tag v-if="candidate.requiresChiefApproval" size="small" type="danger">超限需主任医师审批</el-tag>
              <el-radio
                :model-value="selectedCandidateBedId"
                :value="candidate.bedId"
                class="candidate-radio"
                @change="pickCandidate(candidate)"
              >选中</el-radio>
            </div>
            <p class="candidate-meta">
              {{ candidate.roomType ? labelOf(candidate.roomType) : '标准房型' }}
              · 日费 {{ formatDailyFee(candidate.estimatedDailyFee) }}
              · <span :class="`fee-delta fee-${formatFeeDelta(candidate, transferRecommendation.currentDailyFee).tone}`">
                {{ formatFeeDelta(candidate, transferRecommendation.currentDailyFee).text }}
              </span>
            </p>
            <ul v-if="candidate.reasons?.length" class="candidate-reasons">
              <li v-for="reason in candidate.reasons" :key="reason">{{ reason }}</li>
            </ul>
            <div class="doctor-area" @click.stop>
              <el-button size="small" link type="primary" @click="toggleDoctorCandidates(candidate)">
                {{ expandedDoctorBedId === candidate.bedId ? '收起目标责任医生' : '选择目标责任医生（可选）' }}
              </el-button>
              <span v-if="selectedCandidateBedId === candidate.bedId && selectedDoctorId" class="hint">
                已选转交医生
              </span>
              <div v-if="expandedDoctorBedId === candidate.bedId" class="doctor-list">
                <el-radio-group v-model="selectedDoctorId" class="doctor-radio-group">
                  <el-radio value="">不转交（保留现责任医生）</el-radio>
                  <el-radio
                    v-for="doctor in candidate.doctorCandidates"
                    :key="doctor.doctorId"
                    :value="doctor.doctorId"
                    class="doctor-option"
                  >
                    <span class="doctor-main">
                      {{ doctor.doctorName }} · {{ doctorTitleLabel(doctor.title) }}
                      · 在管患者 {{ doctor.activePatientCount ?? '—' }} 人
                    </span>
                    <span v-if="doctor.specialtyMatch?.length" class="doctor-sub">
                      专科匹配：{{ doctor.specialtyMatch.join('、') }}
                    </span>
                    <span v-if="doctor.reasons?.length" class="doctor-sub">{{ doctor.reasons.join('；') }}</span>
                  </el-radio>
                </el-radio-group>
                <p v-if="!candidate.doctorCandidates?.length" class="hint">该病区暂无推荐医生，可不转交直接调配。</p>
              </div>
            </div>
          </article>
        </div>
        <el-alert
          v-else
          type="warning"
          show-icon
          :closable="false"
          title="暂无可调配的空床，可考虑下方加床方案"
        />
        <div class="transfer-reason">
          <label class="hint">调配原因（必填）</label>
          <el-input v-model="transferRecReason" placeholder="请填写调配原因，如：病情需要转入专科病区" />
          <p v-if="selectedCandidate && !transferRecReason.trim()" class="hint warning-text">
            填写调配原因后可确认调配
          </p>
        </div>
        <section class="add-bed-section">
          <h4>加床方案</h4>
          <template v-if="transferRecommendation.addBedOptions.length">
            <div class="candidate-list">
              <article
                v-for="option in transferRecommendation.addBedOptions"
                :key="addBedKeyOf(option)"
                class="candidate-card add-bed-card"
                :class="{
                  active: selectedAddBedKey === addBedKeyOf(option),
                  disabled: isAddBedOptionDisabled(option, canApproveOverflowBed),
                }"
                @click="!isAddBedOptionDisabled(option, canApproveOverflowBed) && (selectedAddBedKey = addBedKeyOf(option))"
              >
                <div class="candidate-top">
                  <strong>{{ option.wardName }} · {{ option.roomNo }} 房</strong>
                  <el-tag size="small" :type="option.canAdd ? 'success' : 'info'">
                    {{ option.canAdd ? '可加床' : '不可加床' }}
                  </el-tag>
                  <el-tag v-if="option.requiresChiefApproval" size="small" type="danger">超上限需主任医师审批</el-tag>
                </div>
                <p v-if="option.reason" class="candidate-meta">{{ option.reason }}</p>
                <p v-if="optionFeeText(option)" class="candidate-meta">{{ optionFeeText(option) }}</p>
                <p v-if="addBedOptionDisabledHint(option, canApproveOverflowBed)" class="hint warning-text">
                  {{ addBedOptionDisabledHint(option, canApproveOverflowBed) }}
                </p>
              </article>
            </div>
            <div v-if="selectedAddBedOption" class="add-bed-form">
              <el-input v-model="addBedCode" placeholder="新加床位号（必填）" />
              <el-input v-model="addBedReason" placeholder="加床原因（必填）" />
              <el-input-number
                v-model="addBedDailyFee"
                :min="0"
                :precision="2"
                :controls="false"
                placeholder="加床日费（元/日，可空）"
                style="width: 100%"
              />
              <p class="hint">{{ addBedFeeHint }}</p>
              <el-button
                type="primary"
                plain
                :loading="board.saving.value"
                :disabled="!canExecuteAddBed"
                @click="executeAddBedTransfer"
              >创建临时床并转入</el-button>
            </div>
          </template>
          <p v-else class="hint">暂无可加床的病房。</p>
        </section>
      </template>
      <template #footer>
        <div class="transfer-rec-footer">
          <span class="hint audit-hint">本次调配将记录推荐编号与操作人，调配原因与目标床位一并留痕。</span>
          <span class="footer-actions">
            <el-button @click="transferRecOpen = false">取消</el-button>
            <el-button
              type="primary"
              :loading="board.saving.value"
              :disabled="!canConfirmTransfer"
              @click="confirmTransferCandidate"
            >确认调配</el-button>
          </span>
        </div>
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

.summary {
  color: var(--muted);
  font-size: 13px;
  margin: 0 0 10px;
  padding: 0 2px;
  font-variant-numeric: tabular-nums;
}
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
.bed--available { border-color: var(--success); background: var(--success-soft); }
.bed--occupied { border-color: var(--danger); background: var(--danger-soft); }
.bed--reserved { border-color: var(--warning); background: var(--warning-soft); }
.bed--cleaning,
.bed--maintenance { border-color: var(--muted); background: var(--fg-soft); }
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
  border-radius: var(--radius-md);
  cursor: pointer;
  transition:
    border-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    background-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    box-shadow var(--duration-fast, 140ms) var(--ease-out, ease-out),
    transform var(--duration-fast, 140ms) var(--ease-out, ease-out);
}

.bed:hover {
  border-color: var(--accent);
  box-shadow: var(--shadow-sm);
}

.bed:active {
  transform: translateY(0.5px);
}

.bed:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

.bed--hot {
  border-color: var(--accent);
}

.bed--on {
  outline: 2px solid var(--accent);
  box-shadow: var(--focus-ring);
}

.hint,
.error {
  font-size: 12px;
}

.full-ward-alert,
.transfer-rec-button {
  width: 100%;
}

.transfer-rec-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  max-width: 780px;
  margin: 0 auto 12px;
}

.transfer-rec-current {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 16px;
  color: var(--muted);
  font-size: 13px;
}

.cost-switch {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
}

.candidate-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
  max-width: 780px;
  margin: 0 auto;
}

.candidate-card {
  padding: 12px 14px;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  cursor: pointer;
  transition:
    border-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    background-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    box-shadow var(--duration-fast, 140ms) var(--ease-out, ease-out),
    transform var(--duration-fast, 140ms) var(--ease-out, ease-out);
}

.candidate-card:hover:not(.disabled) {
  border-color: var(--accent);
  box-shadow: var(--shadow-sm);
}

.candidate-card:active:not(.disabled) {
  transform: translateY(0.5px);
}

.candidate-card:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

.candidate-card.active {
  border-color: var(--accent);
  outline: 1px solid var(--accent);
  background: var(--accent-soft);
}

.candidate-card.disabled {
  cursor: not-allowed;
  opacity: 0.65;
}

.candidate-top {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.candidate-rank {
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--fg-soft);
  color: var(--muted);
  font-family: var(--font-mono);
  font-variant-numeric: tabular-nums;
  font-size: 12px;
  font-weight: 600;
}

.candidate-radio {
  margin-left: auto;
}

.candidate-meta {
  margin: 6px 0 0;
  color: var(--muted);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}

.fee-up { color: var(--danger); font-variant-numeric: tabular-nums; }
.fee-down { color: var(--success); font-variant-numeric: tabular-nums; }
.fee-flat,
.fee-unknown { color: var(--muted); font-variant-numeric: tabular-nums; }

.candidate-reasons {
  margin: 6px 0 0;
  padding-left: 18px;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.6;
}

.doctor-area {
  margin-top: 8px;
}

.doctor-list {
  margin-top: 6px;
  padding: 10px 12px;
  border: 1px dashed var(--border);
  border-radius: 8px;
}

.doctor-radio-group {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
}

.doctor-option {
  height: auto;
  white-space: normal;
}

.doctor-main {
  display: block;
}

.doctor-sub {
  display: block;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.5;
}

.transfer-reason,
.add-bed-section {
  max-width: 780px;
  margin: 14px auto 0;
}

.transfer-reason {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.add-bed-section h4 {
  margin: 0 0 10px;
}

.add-bed-form {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-top: 10px;
}

.warning-text {
  color: var(--warning);
}

.transfer-rec-footer {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.audit-hint {
  color: var(--muted);
  text-align: left;
}

.footer-actions {
  display: inline-flex;
  gap: 8px;
}

.error {
  color: var(--danger);
}

.bed-detail :deep(.el-button:focus-visible),
.panel :deep(.el-button:focus-visible) {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

@media (max-width: 900px) {
  .bed-detail { width: 100%; }
  .layout {
    grid-template-columns: 1fr;
  }
  .transfer-rec-head,
  .candidate-list,
  .transfer-reason,
  .add-bed-section {
    max-width: 100%;
  }
  .panel {
    padding: 12px;
  }
}

@media (prefers-reduced-motion: reduce) {
  .bed,
  .candidate-card {
    transition: none;
  }
  .bed:active,
  .candidate-card:active:not(.disabled) {
    transform: none;
  }
}
</style>
