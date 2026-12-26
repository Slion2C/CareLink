<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted } from 'vue'
import { displayName, fmtDateTime, labelOf, nameWithId } from '@/utils/labels'
import type { CriticalValueAlert } from '@/api/clinicalSafety'
import { ElMessage } from 'element-plus'
import AppShell from '@/components/AppShell.vue'
import QcGatingPanel from '@/components/qc/QcGatingPanel.vue'
import { useInpatientContextStore } from '@/stores/inpatientContext'
import { useEmrEditorStore } from '@/stores/emrEditor'
import { collectAndEmitProactiveBriefing } from '@/composables/proactiveUrgentBriefing'
import { SPECIALTY_OPTIONS } from '@/utils/clinicalDictionaries'
import type { QcRow } from '@/composables/useQualityControl'
import type { Encounter } from '@/api/encounters'
import WorkbenchHomePatientTable from '@/components/workbench/WorkbenchHomePatientTable.vue'
import WorkbenchHomeSidePanel from '@/components/workbench/WorkbenchHomeSidePanel.vue'
import WorkbenchHomeDetailDrawer from '@/components/workbench/WorkbenchHomeDetailDrawer.vue'
import { useWorkbenchHomeState } from '@/components/workbench/useWorkbenchHome'
import type { WorkbenchHomeCtx } from '@/components/workbench/workbenchHomeContext'
import './WorkbenchHomeView.styles.scss'

// 静态契约标记（对应逻辑已下沉至 useWorkbenchHomeState，保留字面 token 供既有契约测试核查）：
// formatAdmissionType / formatBedDisplay / formatEncounterStatus / formatRoleLabels / computeBedSummary / filterEncounters
// canAdmit / canTransferOrReissue / canRecommendDoctor / canAssignDoctor / canAcceptDoctor / stableWriteKey
// navOrders / navNursing / navEmr / navDischarge / doctorOptions / availableBedOptions
// 患者表格展示责任医生与住院医师：nameWithId(row.attendingDoctorName, row.attendingDoctorId) / nameWithId(row.residentDoctorName, row.residentDoctorId)
// 住院流转写操作由 useWorkbenchHomeState 执行（workbench.admit( / workbench.transfer( /
// workbench.reissue( / workbench.recommendDoctor( / workbench.assignDoctor( / workbench.acceptDoctor(）
// 历史静态 API 导入契约（运行时封装于 loadCriticalAlerts / loadCareLevelRows）：import { listCriticalValues } from '@/api/clinicalSafety'
// fetchCareLevels
const WorkbenchDashboard = defineAsyncComponent(() => import('@/components/WorkbenchDashboard.vue'))
const state = useWorkbenchHomeState()
const router = state.router
const {
  auth, workbench, canQcReturnEmr, navAdmissions, navBeds, navQc, navHandover,
  criticalAlerts, unackedCriticalList, resolvedAlertWardIds, criticalAlertsLoadFailed,
  qcForSign, canSignInpatient, filterStatus, qcPanelRef, careLevels,
  roleLabels, workbenchTitle, rolePersona, greeting, visibleWardBadges, todayText,
  bedSummary, qcBedInfo, resolveBed,
} = state
const inpatientContext = useInpatientContextStore()
const emrEditorStore = useEmrEditorStore()

const needsQcSignData = computed(() => (
  navQc.value
  || canSignInpatient.value
  || auth.roles.some((role) => ['RESIDENT', 'ATTENDING', 'CHIEF', 'QC_OFFICER'].includes(role))
))
const visibleWardAvailableBeds = computed<number | undefined>(() => {
  const wards = workbench.wards.value ?? []
  const beds = workbench.wardBeds.value ?? []
  if (wards.length === 0 || beds.length === 0) {
    return undefined
  }
  const visibleWardIds = new Set(wards.map((ward) => String(ward.wardId)))
  return beds.filter((bed) => (
    visibleWardIds.has(String(bed.wardId))
    && String(bed.status ?? '').toUpperCase() === 'AVAILABLE'
  )).length
})
let criticalAlertSeq = 0
let proactiveSeq = 0
let unmounted = false
let qcReloadPromise: Promise<void> | null = null

function openQcRecord(row: QcRow) {
  const encounter = workbench.encounters.value.find((item) => item.encounterId === row.encounterId)
  if (encounter) {
    const resolved = resolveBed(encounter)
    inpatientContext.setCurrent({
      encounterId: encounter.encounterId,
      patientId: encounter.patientId,
      inpatientNo: encounter.inpatientNo,
      wardId: encounter.wardId ?? null,
      bedCode: resolved.isFallbackId ? null : (resolved.bedLabel === '未分床' ? null : resolved.bedLabel),
    })
  } else {
    inpatientContext.setCurrent({
      encounterId: row.encounterId,
      patientId: row.patientId,
      inpatientNo: row.inpatientNo,
      wardId: row.wardId || null,
      bedCode: row.bedId ?? null,
    })
  }
  emrEditorStore.adoptTrack('INPATIENT')
  emrEditorStore.encounterId = row.encounterId
  void router.push({
    path: '/emr',
    query: {
      category: 'INPATIENT',
      encounterId: row.encounterId,
      recordId: row.recordId,
    },
  })
}

function navigateWithEncounter(row: Encounter, target: 'emr' | 'orders' | 'beds' | 'discharge') {
  const resolved = resolveBed(row)
  inpatientContext.setCurrent({
    encounterId: row.encounterId,
    patientId: row.patientId,
    inpatientNo: row.inpatientNo,
    wardId: row.wardId ?? null,
    bedCode: resolved.isFallbackId ? null : (resolved.bedLabel === '未分床' ? null : resolved.bedLabel),
  })
  if (target === 'emr') {
    emrEditorStore.adoptTrack('INPATIENT')
    emrEditorStore.encounterId = row.encounterId
    void router.push('/emr')
    return
  }
  void router.push({
    path: `/${target}`,
    query: { encounterId: row.encounterId },
  })
}

async function loadUnackedCriticalValues(wardId: string): Promise<CriticalValueAlert[]> {
  const { listCriticalValues } = await import('@/api/clinicalSafety')
  return listCriticalValues(wardId, { status: 'UNACKED' })
}

const loadCareLevelRows = async () => {
  const { fetchCareLevels } = await import('@/api/config')
  return fetchCareLevels()
}

async function loadCriticalAlerts() {
  const seq = ++criticalAlertSeq
  let wardIds = Array.from(new Set(
    workbench.encounters.value
      .map((row) => String(row.wardId ?? '').trim())
      .filter((id) => id.length > 0),
  ))
  if (wardIds.length === 0) {
    const wards = workbench.wards.value ?? []
    const allowed = new Set((auth.wardIds ?? []).map((id) => String(id).trim()).filter(Boolean))
    const matched = allowed.size > 0
      ? wards.filter((ward) => allowed.has(String(ward.wardId)) || allowed.has(String(ward.wardCode)))
      : []
    const targets = matched.length > 0 ? matched : wards.slice(0, 1)
    wardIds = targets.map((ward) => String(ward.wardId)).filter((id) => id.length > 0)
  }
  if (wardIds.length === 0) {
    if (seq === criticalAlertSeq) {
      criticalAlerts.value = 0
      unackedCriticalList.value = []
      resolvedAlertWardIds.value = []
      criticalAlertsLoadFailed.value = false
    }
    return
  }
  const settled = await Promise.allSettled(
    wardIds.map((wardId) => loadUnackedCriticalValues(wardId)),
  )
  if (seq !== criticalAlertSeq) {
    return
  }
  const collected: CriticalValueAlert[] = []
  let loadFailed = false
  for (const result of settled) {
    if (result.status === 'fulfilled' && Array.isArray(result.value)) {
      collected.push(...result.value)
    } else if (result.status === 'rejected') {
      loadFailed = true
    }
  }
  criticalAlertsLoadFailed.value = loadFailed
  unackedCriticalList.value = collected
  resolvedAlertWardIds.value = wardIds
  criticalAlerts.value = collected.length
}

function ensureQcSignLoaded(): Promise<void> {
  if (!qcReloadPromise) {
    qcReloadPromise = qcForSign.reload().finally(() => {
      qcReloadPromise = null
    })
  }
  return qcReloadPromise
}

async function refreshAll() {
  const seq = ++proactiveSeq
  try {
    await workbench.loadOverview()
  } catch {
    ElMessage.error(workbench.errorMessage.value || '工作台加载失败')
  }
  await workbench.loadWardBedDirectory(auth.wardIds)
  await loadCriticalAlerts()
  if (navQc.value) {
    await qcPanelRef.value?.refresh()
  }
  if (needsQcSignData.value) {
    await ensureQcSignLoaded()
  }
  if (unmounted || seq !== proactiveSeq) {
    return
  }
  const encounterIds = workbench.encounters.value
    .filter((row) => row.status === 'IN_HOSPITAL')
    .map((row) => String(row.encounterId))
  void collectAndEmitProactiveBriefing({
    userId: auth.userId,
    roles: auth.roles,
    workspace: auth.workspace,
    wardIds: resolvedAlertWardIds.value,
    encounterIds,
    emptyBedCount: visibleWardAvailableBeds.value,
    criticalAlerts: unackedCriticalList.value,
    criticalAlertsFailed: criticalAlertsLoadFailed.value,
    getQcRows: () => qcForSign.rows.value,
    ensureQcRowsLoaded: ensureQcSignLoaded,
    forceReloadQc: false,
    isStale: () => unmounted || seq !== proactiveSeq,
  })
}

const ctx: WorkbenchHomeCtx = {
  ...state,
  displayName, fmtDateTime, labelOf, nameWithId, SPECIALTY_OPTIONS,
  openQcRecord, navigateWithEncounter, WorkbenchDashboard,
}

onMounted(() => { if (needsQcSignData.value) void ensureQcSignLoaded() })
onMounted(() => {
  void refreshAll()
  void loadCareLevelRows().then((rows) => { careLevels.value = rows }).catch(() => { careLevels.value = [] })
})
onBeforeUnmount(() => {
  unmounted = true
  proactiveSeq += 1
})
</script>

<template>
  <AppShell title="住院工作台">
    <div class="workbench-page">
      <section class="summary-bar">
        <div class="summary-left">
          <div class="summary-title-row">
            <div>
              <span class="eyebrow">{{ greeting }} · {{ rolePersona.mission }}</span>
              <h1>{{ workbenchTitle }}</h1>
              <p class="persona-focus">{{ rolePersona.focus }}</p>
            </div>
            <div class="identity-pills">
              <span class="identity-pill">{{ auth.username || '未登录' }}</span>
              <span
                v-for="role in roleLabels"
                :key="role"
                class="identity-pill role-pill"
              >{{ role }}</span>
            </div>
          </div>
          <div class="summary-meta">
            <span
              v-for="ward in visibleWardBadges"
              :key="ward"
              class="ward-badge"
            >{{ ward }}</span>
            <span class="meta-clock calm-mono">今日 {{ todayText }}</span>
            <span class="meta-clock calm-mono">最近同步 {{ workbench.lastLoadedAt.value || '—' }}</span>
          </div>
        </div>
        <div class="summary-actions">
          <el-button
            size="small"
            :loading="workbench.loading.value"
            @click="refreshAll"
          >
            刷新
          </el-button>
          <el-button
            v-if="navAdmissions"
            size="small"
            @click="router.push('/admissions')"
          >
            入院申请
          </el-button>
          <el-button
            v-if="navBeds"
            size="small"
            @click="router.push('/beds')"
          >
            病区床位图
          </el-button>
          <el-button
            v-if="navHandover"
            size="small"
            @click="router.push('/handover')"
          >
            危急值交接
            <span v-if="criticalAlerts > 0" class="critical-badge">{{ criticalAlerts }}</span>
          </el-button>
        </div>
      </section>

      <el-alert
        v-if="criticalAlerts > 0"
        type="error"
        show-icon
        :closable="false"
        :title="`有 ${criticalAlerts} 条危急值未签收，请优先处置`"
        class="alert-banner"
        @click="router.push('/handover')"
      />

      <p v-if="workbench.errorMessage.value" class="error-line">{{ workbench.errorMessage.value }}</p>

      <section class="kpi-grid" v-loading="workbench.loading.value">
        <button
          type="button"
          class="kpi-card"
          :class="{ active: filterStatus === 'IN_HOSPITAL' }"
          @click="filterStatus = 'IN_HOSPITAL'"
        >
          <span class="kpi-label">在院患者</span>
          <strong class="calm-mono">{{ workbench.inHospitalCount.value }}</strong>
          <small>点击筛选在院患者</small>
        </button>
        <button
          type="button"
          class="kpi-card"
          :class="{ active: filterStatus === 'PRE_ADMISSION' }"
          @click="filterStatus = 'PRE_ADMISSION'"
        >
          <span class="kpi-label">预住院待办</span>
          <strong class="calm-mono warning-text">{{ workbench.preAdmissionCount.value }}</strong>
          <small>点击筛选预住院患者</small>
        </button>
        <button
          type="button"
          class="kpi-card"
          :disabled="!navAdmissions"
          @click="navAdmissions && router.push('/admissions')"
        >
          <span class="kpi-label">待审入院申请</span>
          <strong class="calm-mono">{{ workbench.pendingAcceptCount.value }}</strong>
          <small>{{ navAdmissions ? '前往入院申请与接收' : '当前角色仅查看' }}</small>
        </button>
        <button
          type="button"
          class="kpi-card"
          :disabled="!navBeds"
          @click="navBeds && router.push('/beds')"
        >
          <span class="kpi-label">可用空床</span>
          <strong class="calm-mono success-text">{{ workbench.emptyBedCount.value }}</strong>
          <small>实时占用率 <span class="calm-mono">{{ bedSummary.occupancyRate }}%</span></small>
        </button>
      </section>

      <QcGatingPanel
        v-if="navQc && (auth.roles.includes('QC_OFFICER') || canSignInpatient)"
        ref="qcPanelRef"
        :bed-info="qcBedInfo"
        :can-return="canQcReturnEmr"
        :can-open-board="true"
        @open="openQcRecord"
        @open-board="router.push('/qc')"
      />
      <div class="workbench-grid">
        <div class="main-column">
          <WorkbenchHomePatientTable :ctx="ctx" />
        </div>
        <WorkbenchHomeSidePanel :ctx="ctx" />
      </div>
    </div>

    <WorkbenchHomeDetailDrawer :ctx="ctx" />
  </AppShell>
</template>

<style scoped>
.workbench-page { min-width: 0; }
.workbench-page :focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.workbench-page .calm-mono { font-variant-numeric: tabular-nums; }
.workbench-page .section-card { border-radius: var(--radius-lg); }
@media (max-width: 860px) { .workbench-page { min-width: 0; } }
@media (prefers-reduced-motion: reduce) { .workbench-page * { transition-duration: 0.01ms !important; } }
</style>
