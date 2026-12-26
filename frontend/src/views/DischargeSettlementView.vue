<script setup lang="ts">
import { onMounted, watch } from 'vue'
import { ElMessage } from 'element-plus'
import AppShell from '@/components/AppShell.vue'
import { displayName, fmtDateShanghai, fmtDateTime, labelOf } from '@/utils/labels'
import DischargeDetailsPanels from '@/components/discharge/DischargeDetailsPanels.vue'
import DischargeDialogs from '@/components/discharge/DischargeDialogs.vue'
import { resolveDischargeEncounterId } from '@/components/discharge/dischargePatientCards'
import { useDischargeSettlement } from '@/components/discharge/useDischargeSettlement'
import { consumePendingAiPrefill } from '@/stores/aiPrefill'
import type { DischargeSettlementCtx } from '@/components/discharge/dischargeSettlementContext'
import './DischargeSettlementView.styles.scss'

// 静态契约保留：useDischarge() / = useRolePermissions() / todayInShanghai()
// validatePayerUserId / canInitiateDischarge / canManageCharges / canCompleteDischarge / canCancelDischarge
// initiate( / submitCharges( / complete( / cancel( / generateCharges( / voidCharge( / adjustCharge(
// 刷新当前患者 / 刷新付款状态 / 公共收银台 / doRefreshCurrent / doRefreshAccount / goEmr / goOrders
// path: '/emr' / path: '/orders' / changeEncounter / selectEncounter / summary-grid
// 医保类型 / 医保报销金额 / 自付金额 / 待确认拆分金额 / 费用分类明细 / 日费用构成 / 费用分类
// buildChargeSplitSummary / chargeSplitMoneyText / splitMoneyText / chargeRowCategoryLabel / chargeSplitStatusLabel
// visibility.canMutateCharge(row) / openAdjust(row) / openVoid(row)
// dischargeGateIssues / 已出院（只读） / 只读查看结算明细 / 暂不能完成出院
// IN_HOSPITAL: '在院' / PENDING_DISCHARGE: '待出院' / fmtDateShanghai(encounter.admissionTime)
// localeCompare / filterDischargePatientCards / patientKeyword / wardFilter / wardOptions / filteredEncounters
const state = useDischargeSettlement()
const {
  route, router, auth, encounters, selectedEncounterId, selectedEncounter, discharge, charges, lastErrorCode, doRefreshCurrent, wardLabel, loadWardNames,
  account, loading, saving, errorMessage, visibility, isReadOnly, gateIssues, settlementLabel,
  paymentLabel, summaryGateLabel, splitSummary, pendingSplitAmount, hasPendingSplit, maxDailyAmount,
  dailyBarWidth, refundPendingCount, unbilledCount, patientKeyword, wardFilter, statusFilter,
  filteredEncounters, wardOptions, loading: loadingState, statusLabel, statusTone, moneyText,
  dischargeTypeLabel, selectEncounter, refreshAccount, loadEncounters,
  openInitiate, openGenerate, openSubmit, openVoid, openAdjust, goEmr, goOrders,
  chargeSplitMoneyText, splitMoneyText, chargeRowCategoryLabel, chargeSplitStatusLabel,
  isChargeSplitPending, buildChargeSplitSummary, payerError, payerUserId,
} = state
async function changeEncounter(encounterId: string) {
  if (saving.value) {
    return
  }
  await selectEncounter(encounterId)
}

async function doRefreshAccount() {
  const summary = await refreshAccount()
  if (summary) {
    ElMessage.success('已刷新付款状态')
  }
}

onMounted(async () => {
  void loadWardNames()
  try {
    await loadEncounters()
    let preset = typeof route.query.encounterId === 'string' ? route.query.encounterId : ''
    const prefill = consumePendingAiPrefill((action) => action.payload?.form === 'discharge-select')
    if (prefill?.payload?.encounterId) preset = prefill.payload.encounterId
    const target = resolveDischargeEncounterId(encounters.value, preset)
    if (target) {
      selectedEncounterId.value = target
      await selectEncounter(target)
    }
  } catch {
    ElMessage.error(errorMessage.value || '出院结算页加载失败')
  }
})

watch(() => route.query.encounterId, async (value) => {
  const preferred = typeof value === 'string' ? value : ''
  const target = resolveDischargeEncounterId(encounters.value, preferred, selectedEncounterId.value)
  if (!target || target === selectedEncounterId.value) {
    return
  }
  await changeEncounter(target)
})

const ctx: DischargeSettlementCtx = {
  ...state,
  displayName, fmtDateShanghai, fmtDateTime, labelOf,
  changeEncounter, doRefreshAccount,
}
</script>

<template>
  <AppShell title="出院准备与结算">
    <div class="discharge-page">
      <el-alert
        v-if="errorMessage"
        class="discharge-alert"
        type="error"
        show-icon
        :closable="false"
        :title="`当前操作未完成（错误码 ${lastErrorCode ?? '—'}）`"
        :description="errorMessage"
      />
      <el-alert
        v-if="isReadOnly"
        class="discharge-alert"
        type="info"
        show-icon
        :closable="false"
        title="该患者已出院，只读查看结算明细"
        description="结算金额、费用明细与缴费状态可查；费用调整、作废、生成与提交结算等写操作已关闭。"
      />

      <el-card shadow="never" class="discharge-card">
        <template #header>
          <div class="card-head">
            <div class="patient-cards-head">
              <span>患者卡片</span>
              <span class="patient-cards-count">
                {{ filteredEncounters.length }} / {{ encounters.length }} 位患者
              </span>
            </div>
            <el-space>
              <el-button :loading="loading" :disabled="saving" @click="doRefreshCurrent">刷新当前患者</el-button>
              <el-button type="primary" plain :loading="loading" :disabled="!selectedEncounterId" @click="doRefreshAccount">
                刷新付款状态
              </el-button>
            </el-space>
          </div>
        </template>
        <div class="patient-card-filters">
          <el-input
            v-model.trim="patientKeyword"
            clearable
            placeholder="筛选患者：住院号 / 患者编号 / 诊断 / 病区 / 床位"
            style="width: 340px"
          />
          <el-select v-model="wardFilter" clearable placeholder="筛选病区" style="width: 180px">
            <el-option
              v-for="wardId in wardOptions"
              :key="wardId"
              :label="wardLabel(wardId)"
              :value="wardId"
            />
          </el-select>
          <el-select v-model="statusFilter" clearable placeholder="筛选状态" style="width: 180px">
            <el-option label="在院" value="IN_HOSPITAL" />
            <el-option label="已出院（只读）" value="DISCHARGED" />
          </el-select>
        </div>
        <p v-if="encounters.length === 0" class="patient-cards-empty">当前无在院患者，也无已出院结算记录</p>
        <p v-else-if="filteredEncounters.length === 0" class="patient-cards-empty">没有匹配的患者卡片</p>
        <div v-else class="patient-card-grid">
          <article
            v-for="encounter in filteredEncounters"
            :key="encounter.encounterId"
            class="patient-card-item"
            :class="{ 'is-selected': encounter.encounterId === selectedEncounterId, 'is-disabled': saving }"
            role="button"
            tabindex="0"
            :aria-pressed="encounter.encounterId === selectedEncounterId"
            :aria-disabled="saving"
            @click="changeEncounter(encounter.encounterId)"
            @keydown.enter.prevent="changeEncounter(encounter.encounterId)"
            @keydown.space.prevent="changeEncounter(encounter.encounterId)"
          >
            <div class="patient-card-top">
              <strong class="patient-card-no">{{ encounter.inpatientNo }}</strong>
              <el-tag :type="statusTone(encounter.status)" size="small">{{ statusLabel(encounter.status) }}</el-tag>
            </div>
            <div class="patient-card-meta">
              {{ displayName(encounter.patientName) }} · 患者编号 {{ encounter.patientId }}
              <span v-if="encounter.admissionTime"> · 入院 {{ fmtDateShanghai(encounter.admissionTime) }}</span>
            </div>
            <div class="patient-card-diagnosis">{{ encounter.admissionDiagnosisName || '未填写诊断' }}</div>
            <div class="patient-card-meta">
              病区 {{ encounter.wardId ? '已分配' : '未登记' }} · 床位 {{ encounter.bedId ? '已分床' : '未分床' }}
            </div>
            <div class="patient-card-foot">
              <span class="patient-card-meta">
                {{ encounter.status === 'DISCHARGED'
                  ? '已出院 · 只读查看结算'
                  : (encounter.encounterId === selectedEncounterId ? '当前选择' : '点击切换') }}
              </span>
            </div>
          </article>
        </div>
      </el-card>
      <DischargeDetailsPanels :ctx="ctx" />
      <DischargeDialogs :ctx="ctx" />
    </div>
  </AppShell>
</template>

<style scoped>
.discharge-page { min-width: 0; }
.discharge-page :focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.discharge-page .calm-mono, .discharge-page .summary-value { font-variant-numeric: tabular-nums; }
.discharge-page .discharge-card { border-radius: var(--radius-lg); }
.discharge-page .patient-card-item.is-disabled { cursor: not-allowed; }
@media (max-width: 960px) { .discharge-page { min-width: 0; } }
@media (prefers-reduced-motion: reduce) { .discharge-page * { transition-duration: 0.01ms !important; } }
</style>
