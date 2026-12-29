<script setup lang="ts">
import { computed, defineAsyncComponent, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import AppShell from '@/components/AppShell.vue'
import type { BedInfo } from '@/components/CanvasBedMap.vue'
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

import BedBoardTempDialog from '@/components/beds/BedBoardTempDialog.vue'
import BedBoardTransferRecommendDialog from '@/components/beds/BedBoardTransferRecommendDialog.vue'
import { useBedBoardViewState } from '@/components/beds/useBedBoardViewState'
import { useAuthStore } from '@/stores/auth'
import {
  wardCandidatesForActor, visibleWardsWithResponsible, NO_AUTHORIZED_WARD_MESSAGE, type WardScopeEncounter,
} from '@/utils/wardScope'
import type { BedBoardViewCtx } from '@/components/beds/bedBoardViewContext'
import './BedBoardView.styles.scss'

const CanvasBedMap = defineAsyncComponent(() => import('@/components/CanvasBedMap.vue'))
const route = useRoute()
const auth = useAuthStore()
// 可选病区 = 授权 ∪ 责任：医生科室未对齐、wardIds 未下发时后端按责任关系
// 放行责任病区，前端须纳入可选并默认选中，不能误报无授权病区。
const wardActor = computed(() => ({ wardIds: auth.wardIds, departmentId: auth.departmentId, roles: auth.roles }))
// 责任病区按首次未收窄患者列表固定，选中后列表收窄不让其他责任病区消失。
const wardScopeEncounters = ref<WardScopeEncounter[]>([])
const authorizedWards = computed(() => visibleWardsWithResponsible(
  board.wards.value, wardActor.value,
  wardScopeEncounters.value.length > 0 ? wardScopeEncounters.value : board.encounters.value))
const initialLoaded = ref(false)
const noAuthorizedWard = computed(() =>
  initialLoaded.value && board.wards.value.length > 0 && authorizedWards.value.length === 0)
const state = useBedBoardViewState()
const {
  board, canManageBed, statusFilter, selectedEncounterId, selectedBed, releaseReason, transferReason, targetBedId, tempOpen, tempRoomId, tempBedCode, tempReason, tempDailyFee, recommendKey, assignKey, releaseKey, transferKey, tempKey,
  transferRecLoading, statusOptions, selectedWard, cadBeds, cadRecommended, selectedBedEncounter, selectedEncounter, bedOperations, transferTargetOptions, canOpenTransferRecommend, currentWardFull, transferRecommendation, optionFeeText,
  fetchTransferRecommend, openTransferRecommend,
} = state
function pickCadBed(bed: BedInfo) {
  const found = board.beds.value.find((b) => b.bedId === bed.id)
  if (found) pickBed(found)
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
  const preset = typeof route.query.encounterId === 'string' ? route.query.encounterId : ''
  selectedEncounterId.value = preset
  try {
    await board.loadWards()
  } catch {
    ElMessage.error(board.errorMessage.value || '床位看板加载失败')
  }
  // 先拉患者列表推导责任病区（未选病区时后端按本人读范围过滤），默认选责任病区。
  await board.loadEncounters().catch(() => ElMessage.error(board.errorMessage.value || '患者列表加载失败'))
  wardScopeEncounters.value = [...board.encounters.value]
  const presetEncounter = board.encounters.value.find((item) => item.encounterId === preset)
  const candidates = wardCandidatesForActor(board.wards.value, wardActor.value, board.encounters.value, presetEncounter)
  let selected = false
  for (const candidate of candidates) {
    try { await board.selectWard(candidate.wardId); selected = true; break } catch { /* 无权顺延下一病区 */ }
  }
  initialLoaded.value = true
  if (!selected && board.wards.value.length > 0) {
    ElMessage.error(candidates.length === 0 ? NO_AUTHORIZED_WARD_MESSAGE : board.errorMessage.value || '病区床位加载失败')
  }
  if (selected) { // 按选中病区收窄在院患者列表，与切病区口径一致
    await board.loadEncounters().catch(() => ElMessage.error(board.errorMessage.value || '患者列表加载失败'))
  }
  if (preset) {
    selectedEncounterId.value = resolveBedBoardEncounterId(board.beds.value, board.encounters.value, preset)
    if (selectedEncounterId.value) {
      const matched = board.beds.value.find((b) => b.currentEncounterId === selectedEncounterId.value)
      if (matched) {
        pickBed(matched)
      }
    }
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
  // 选病区失败不中断患者加载
  await board.selectWard(wardId).catch(() => {
    ElMessage.error(board.errorMessage.value || '病区床位加载失败')
  })
  await board.loadEncounters().catch(() => {
    ElMessage.error(board.errorMessage.value || '患者列表加载失败')
  })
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
  const assignmentType = selectedEncounter.value?.bedId ? 'TRANSFER' : 'ADMISSION'
  const payload = {
    encounterId: selectedEncounterId.value,
    bedId: selectedBed.value.bedId,
    assignmentType,
  }
  const key = stableWriteKey(assignKey, payload)
  try {
    await board.assignBedToEncounter(selectedEncounterId.value, {
      bedId: payload.bedId,
      assignmentType: payload.assignmentType,
    }, key)
    resetWriteKey(assignKey)
    ElMessage.success(assignmentType === 'TRANSFER' ? '已转床至目标空床' : '已占床')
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
  const bedCode = requireText(tempBedCode.value, '床位号', 16)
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


// 看板辅助标记：displayName(enc.patientName) / naturalCompare(a[0], b[0])
// 调配弹窗拆分标记：费用优先 / 转交目标责任医生（可选） / 不转交（保留现责任医生） / 创建临时床并转入
// 本次调配将记录推荐编号与操作人 / transferEngineLabel(transferRecommendation.engine)
// transferRecommendation.engine !== 'NONE'
// 静态契约保留：canRecommendBed / canApproveOverflowBed（由 ...state 透传 ctx）
const ctx: BedBoardViewCtx = {
  ...state,
  bedStatusLabel, displayName, fmtDateTime, labelOf, nameWithId,
  formatDailyFee, formatFeeDelta, doctorTitleLabel, transferEngineLabel, transferScopeLabel,
  isAddBedOptionDisabled, addBedOptionDisabledHint,
  pickCadBed, pickBed, createTemp, fetchTransferRecommend, openTransferRecommend,
  optionFeeText,
}
</script>

<template>
  <AppShell title="病区床位看板">
    <div class="layout bed-board-page">
      <section>
        <div class="toolbar">
          <el-select :model-value="board.selectedWardId.value" placeholder="选择病区" @change="changeWard">
            <el-option v-for="ward in authorizedWards" :key="ward.wardId" :label="ward.wardName" :value="ward.wardId" />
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
        <el-alert v-if="noAuthorizedWard" type="warning" show-icon :closable="false" :title="NO_AUTHORIZED_WARD_MESSAGE" />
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
    <BedBoardTempDialog :ctx="ctx" />
    <BedBoardTransferRecommendDialog :ctx="ctx" />
  </AppShell>
</template>

<style scoped>
.bed-board-page { min-width: 0; }
.bed-board-page :focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.bed-board-page .calm-mono { font-variant-numeric: tabular-nums; }
.bed-board-page .section-card { border-radius: var(--radius-lg); }
@media (max-width: 860px) { .bed-board-page { min-width: 0; } }
@media (prefers-reduced-motion: reduce) { .bed-board-page * { transition-duration: 0.01ms !important; } }
.bed-board-page .state-hint.phase-empty, .bed-board-page .state-hint.phase-occupied, .bed-board-page .state-hint.phase-cleaning { min-width: 0; }
</style>
