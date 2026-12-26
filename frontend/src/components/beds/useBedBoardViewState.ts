import { computed, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import type { BedInfo } from '@/components/CanvasBedMap.vue'
import {
  canTransferToTargetBed,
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
  formatDailyFee,
  formatFeeDelta,
  isAddBedOptionDisabled,
  transferEngineLabel,
  transferScopeLabel,
  doctorTitleLabel,
} from '@/components/beds/transferRecommendation'
import { bedStatusLabel, displayName, fmtDateTime, labelOf, nameWithId } from '@/utils/labels'
import { naturalCompare } from '@/utils/listOrdering'
import { emptyWriteKey, resetWriteKey, stableWriteKey } from '@/utils/stableWriteKey'

export function useBedBoardViewState() {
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
  const bedCode = requireText(addBedCode.value, '床位号', 16)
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

  return {
    board,
    canRecommendBed,
    canManageBed,
    canApproveOverflowBed,
    statusFilter,
    selectedEncounterId,
    selectedBed,
    releaseReason,
    transferReason,
    targetBedId,
    tempOpen,
    tempRoomId,
    tempBedCode,
    tempReason,
    tempDailyFee,
    recommendKey,
    assignKey,
    releaseKey,
    transferKey,
    tempKey,
    transferRecOpen,
    transferRecLoading,
    transferRecError,
    preferCostEfficient,
    selectedCandidateBedId,
    expandedDoctorBedId,
    selectedDoctorId,
    transferRecReason,
    selectedAddBedKey,
    addBedCode,
    addBedReason,
    addBedDailyFee,
    createdAddBed,
    transferRecKey,
    confirmTransferKey,
    addBedCreateKey,
    addBedTransferKey,
    statusOptions,
    bedPatient,
    filteredBeds,
    selectedWard,
    roomOptions,
    rooms,
    cadBeds,
    cadRecommended,
    highlighted,
    selectedBedEncounter,
    selectedEncounter,
    bedOperations,
    transferTargetOptions,
    occupiedBedSelected,
    canOpenTransferRecommend,
    currentWardFull,
    transferRecommendation,
    selectedCandidate,
    addBedKeyOf,
    selectedAddBedOption,
    canConfirmTransfer,
    canExecuteAddBed,
    tempFeeHint,
    addBedFeeHint,
    optionFeeText,
    fetchTransferRecommend,
    openTransferRecommend,
    pickCandidate,
    toggleDoctorCandidates,
    transferEncounterVersion,
    handleTransferConflict,
    confirmTransferCandidate,
    executeAddBedTransfer,
  }
}
