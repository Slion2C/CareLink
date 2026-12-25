<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { fmtDateTime, labelOf, sanitizeDisplayText } from '@/utils/labels'
import dayjs from 'dayjs'
import { useRoute, useRouter } from 'vue-router'
import AppShell from '@/components/AppShell.vue'
import {
  extractAllergyWarnings,
  isAllergyWarningText,
  useClinicalSafety,
} from '@/composables/useClinicalSafety'
import { useRolePermissions } from '@/composables/useRolePermissions'
import { safeMessage } from '@/composables/clinicalAsync'
import { useAuthStore } from '@/stores/auth'
import type { Ward } from '@/api/config'
import type { CriticalValueAlert } from '@/api/clinicalSafety'

const safety = useClinicalSafety()
const { canAckCriticalValue } = useRolePermissions()
const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

const activeTab = ref('critical')
const selectedWardId = ref('')
const criticalFilter = ref({ status: '', sourceType: '' })
const shiftCode = ref('DAY')
const handoverDate = ref(dayjs().format('YYYY-MM-DD'))
const ackDialogOpen = ref(false)
const ackTarget = ref<CriticalValueAlert | null>(null)
const actionNote = ref('')
const lastAcked = ref<CriticalValueAlert | null>(null)

const unackedCount = computed(() => safety.alerts.value.filter((a) => a.status === 'UNACKED').length)
const escalatedCount = computed(() => safety.alerts.value.filter((a) => a.escalated).length)
const closedCount = computed(() => safety.alerts.value.filter((a) => a.status === 'CLOSED').length)
const visibleWards = computed<Ward[]>(() => {
  if (auth.wardIds.length === 0) {
    return safety.wards.value
  }
  const allowed = new Set(auth.wardIds)
  return safety.wards.value.filter((ward) => allowed.has(ward.wardId) || allowed.has(ward.wardCode))
})

function normalizeStatusFilter(raw: unknown): '' | 'UNACKED' | 'CLOSED' | null {
  const normalized = String(raw ?? '').trim().toUpperCase()
  if (normalized === 'UNACKED' || normalized === 'CLOSED') return normalized
  if (normalized === '') return ''
  return null
}

function applyStatusFilter(raw: unknown, forceReload = false) {
  const next = normalizeStatusFilter(raw)
  if (next === null) return
  activeTab.value = 'critical'
  const changed = criticalFilter.value.status !== next
  criticalFilter.value.status = next
  if (selectedWardId.value && (changed || forceReload)) {
    void reloadAlerts()
  }
}

let prefillsHandler: (() => void) | null = null

/** 主动播报同一 URL 再次点击时仅派发 ai-prefill：从 sessionStorage 读取目标 status 并重新应用筛选。 */
function consumeAiPrefill() {
  if (typeof sessionStorage === 'undefined') return
  const raw = sessionStorage.getItem('ai-pending-prefill')
  if (!raw) return
  try {
    const action = JSON.parse(raw)
    const navigateTo = String(action?.navigateTo ?? '')
    const [path, queryString = ''] = navigateTo.split('#')[0].split('?')
    if (path !== '/handover') return
    sessionStorage.removeItem('ai-pending-prefill')
    let status = ''
    if (queryString) {
      status = new URLSearchParams(queryString).get('status') ?? ''
    }
    if (!status && action?.payload?.status) {
      status = String(action.payload.status)
    }
    const normalized = normalizeStatusFilter(status)
    if (normalized === 'UNACKED' || normalized === 'CLOSED') {
      applyStatusFilter(normalized, true)
    }
  } catch {
    // 预填内容非法时忽略
  }
}

onMounted(async () => {
  if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
    prefillsHandler = () => consumeAiPrefill()
    window.addEventListener('ai-prefill', prefillsHandler)
  }
  consumeAiPrefill()
  const initialStatus = String(route.query.status ?? '').trim().toUpperCase()
  if (initialStatus === 'UNACKED' || initialStatus === 'CLOSED') {
    criticalFilter.value.status = initialStatus
  }
  try {
    await safety.loadWards()
    const first = visibleWards.value[0]
    selectedWardId.value = first?.wardId ?? ''
    if (selectedWardId.value) {
      await reloadAll()
    }
  } catch {
    safeMessage('error', safety.errorMessage.value || '病区列表加载失败')
  }
})

onBeforeUnmount(() => {
  if (prefillsHandler && typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
    window.removeEventListener('ai-prefill', prefillsHandler)
  }
  prefillsHandler = null
})

watch(
  () => route.query.status,
  (nextStatus) => {
    const normalized = String(nextStatus ?? '').trim().toUpperCase()
    if (normalized === '' || normalized === 'UNACKED' || normalized === 'CLOSED') {
      applyStatusFilter(normalized)
    }
  },
)

function currentAlertFilter() {
  return {
    status: criticalFilter.value.status || undefined,
    sourceType: criticalFilter.value.sourceType || undefined,
  }
}

async function reloadAlerts() {
  if (!selectedWardId.value) {
    return
  }
  try {
    await safety.loadAlerts(selectedWardId.value, currentAlertFilter())
  } catch {
    safeMessage('error', safety.errorMessage.value || '危急值队列加载失败')
  }
}

async function reloadHandover() {
  if (!selectedWardId.value) {
    return
  }
  try {
    await safety.loadHandover(selectedWardId.value, {
      shiftCode: shiftCode.value,
      date: handoverDate.value || undefined,
    })
  } catch {
    safeMessage('error', safety.errorMessage.value || '交接班报告加载失败')
  }
}

async function reloadAll() {
  await Promise.all([reloadAlerts(), reloadHandover()])
}

async function changeWard(wardId: string) {
  selectedWardId.value = wardId
  lastAcked.value = null
  await reloadAll()
}

function openAck(alert: CriticalValueAlert) {
  if (!canAckCriticalValue.value) {
    return
  }
  ackTarget.value = alert
  actionNote.value = ''
  ackDialogOpen.value = true
}

async function confirmAck() {
  if (!ackTarget.value || !selectedWardId.value) {
    return
  }
  const wardAtStart = selectedWardId.value
  const note = actionNote.value.trim()
  if (!note) {
    safeMessage('warning', '请填写处置说明')
    return
  }
  try {
    const acked = await safety.ackAlert(wardAtStart, ackTarget.value.alertId, {
      actionNote: note,
      version: ackTarget.value.version,
    })
    if (selectedWardId.value !== wardAtStart) {
      ackDialogOpen.value = false
      return
    }
    lastAcked.value = acked
    ackDialogOpen.value = false
    safeMessage('success', '危急值已签收处置')
  } catch {
    if (selectedWardId.value === wardAtStart) {
      safeMessage('error', safety.errorMessage.value || '危急值签收失败')
    }
  }
}

function openEmrDraft(alert: CriticalValueAlert) {
  const query: Record<string, string> = { category: 'INPATIENT' }
  if (alert.linkedEmrRecordId) {
    query.recordId = alert.linkedEmrRecordId
  }
  if (alert.encounterId) {
    query.encounterId = alert.encounterId
  }
  void router.push({ path: '/emr', query })
}

function flagLabel(flag: string): string {
  return labelOf(flag)
}

function statusLabel(status: string): string {
  if (status === 'UNACKED') return '待签收'
  if (status === 'ACKED') return '已签收'
  if (status === 'CLOSED') return '已闭环'
  return labelOf(status)
}

function statusTagType(status: string): 'danger' | 'warning' | 'success' | 'info' {
  if (status === 'UNACKED') return 'danger'
  if (status === 'ACKED') return 'warning'
  if (status === 'CLOSED') return 'success'
  return 'info'
}

function shiftLabel(code: string): string {
  if (code === 'DAY') return '白班'
  if (code === 'EVENING') return '小夜班'
  if (code === 'NIGHT') return '大夜班'
  return labelOf(code)
}
</script>

<template>
  <AppShell title="危急值与交接班">
    <section class="safety__hero">
      <div class="safety__toolbar">
        <div class="safety__ward">
          <span class="eyebrow">CRITICAL VALUE &amp; HANDOVER</span>
          <el-select
            :model-value="selectedWardId"
            placeholder="选择病区"
            class="safety__ward-select"
            @change="changeWard"
          >
            <el-option
              v-for="ward in visibleWards"
              :key="ward.wardId"
              :label="`${ward.wardName} ${ward.wardCode}`"
              :value="ward.wardId"
            />
          </el-select>
        </div>
        <span class="safety__refresh-hint">签收与交接数据按当前病区实时加载</span>
      </div>

      <div class="safety__banner" :class="{ 'is-alert': unackedCount > 0 }">
        <div class="safety__banner-main">
          <strong>{{ unackedCount > 0 ? `有 ${unackedCount} 条危急值未签收` : '当前无未签收危急值' }}</strong>
          <span>{{ escalatedCount > 0 ? `其中 ${escalatedCount} 条已超时升级，请立即处置` : '危急值上报后需在处置截止前签收并记录处置' }}</span>
        </div>
        <div class="safety__banner-stats">
          <span>未签收 <b class="calm-mono">{{ unackedCount }}</b></span>
          <span>已升级 <b class="calm-mono">{{ escalatedCount }}</b></span>
          <span>已闭环 <b class="calm-mono">{{ closedCount }}</b></span>
        </div>
      </div>
    </section>

    <el-alert
      v-if="safety.errorMessage.value"
      class="safety__alert"
      :title="safety.errorMessage.value"
      type="error"
      show-icon
      :closable="false"
    />

    <el-alert
      v-if="lastAcked"
      class="safety__alert"
      type="success"
      show-icon
      :closable="false"
    >
      <template #title>
        <span class="safety__acked-text">
          危急值 {{ lastAcked.alertNo }} 已签收，自动生成病程草稿
          <el-tag v-if="lastAcked.linkedEmrRecordId" type="success" size="small" class="safety__inline-tag">已生成病程草稿</el-tag>
          <el-button
            v-if="lastAcked.linkedEmrRecordId"
            link
            type="primary"
            class="safety__inline-action"
            @click="openEmrDraft(lastAcked)"
          >
            查看病程草稿
          </el-button>
        </span>
      </template>
    </el-alert>

    <section class="section-card safety__tabs-card">
      <el-tabs v-model="activeTab" class="safety__tabs">
      <el-tab-pane label="危急值队列与处置" name="critical">
        <div class="safety__filters">
          <el-select v-model="criticalFilter.status" clearable placeholder="状态" class="safety__filter-status" @change="reloadAlerts">
            <el-option label="待签收" value="UNACKED" />
            <el-option label="已签收" value="ACKED" />
            <el-option label="已闭环" value="CLOSED" />
          </el-select>
          <el-select v-model="criticalFilter.sourceType" clearable placeholder="来源" class="safety__filter-source" @change="reloadAlerts">
            <el-option label="检验" value="LIS" />
            <el-option label="影像" value="PACS" />
          </el-select>
          <el-button type="primary" @click="reloadAlerts">刷新队列</el-button>
        </div>
        <el-table v-loading="safety.loadingAlerts.value" :data="safety.alerts.value" row-key="alertId" empty-text="本病区暂无危急值上报">
          <el-table-column prop="bedCode" label="床位" width="90" />
          <el-table-column prop="inpatientNo" label="住院号" width="150" />
          <el-table-column label="来源" width="80"><template #default="{ row }">{{ row.sourceType === 'LIS' ? '检验' : row.sourceType === 'PACS' ? '影像' : labelOf(row.sourceType) }}</template></el-table-column>
          <el-table-column label="危急值项目" min-width="190">
            <template #default="{ row }">
              <span>{{ row.itemName }}</span>
              <div class="safety__value calm-mono">{{ row.valueText }}</div>
              <div v-if="row.refRange" class="safety__muted">参考范围：{{ row.refRange }}</div>
            </template>
          </el-table-column>
          <el-table-column label="上报时间" min-width="160"><template #default="{ row }">{{ fmtDateTime(row.reportedAt) }}</template></el-table-column>
          <el-table-column label="处置截止" min-width="160"><template #default="{ row }">{{ fmtDateTime(row.deadlineAt) }}</template></el-table-column>
          <el-table-column label="状态" width="120">
            <template #default="{ row }">
              <span class="safety__status-group">
                <el-tag :type="statusTagType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
                <el-tag v-if="row.escalated" type="danger" size="small">已升级</el-tag>
              </span>
            </template>
          </el-table-column>
          <el-table-column label="处置记录" min-width="180">
            <template #default="{ row }">
              <div v-if="row.actionNote">{{ row.actionNote }}</div>
              <div v-if="row.handledAt" class="safety__muted">处置时间：{{ fmtDateTime(row.handledAt) }}</div>
              <div v-if="row.linkedEmrRecordId" class="safety__muted">已生成病程草稿</div>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="130">
            <template #default="{ row }">
              <el-button
                v-if="canAckCriticalValue && row.status === 'UNACKED'"
                type="primary"
                link
                @click="openAck(row)"
              >
                签收处置
              </el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="SBAR 班次交接班" name="handover">
        <div class="safety__filters">
          <el-select v-model="shiftCode" class="safety__filter-shift" @change="reloadHandover">
            <el-option label="白班" value="DAY" />
            <el-option label="小夜班" value="EVENING" />
            <el-option label="大夜班" value="NIGHT" />
          </el-select>
          <el-date-picker
            v-model="handoverDate"
            type="date"
            value-format="YYYY-MM-DD"
            placeholder="业务日期"
            class="safety__filter-date"
            @change="reloadHandover"
          />
          <el-button type="primary" @click="reloadHandover">重新生成</el-button>
        </div>

        <div v-loading="safety.loadingHandover.value">
          <template v-if="safety.handover.value">
            <div class="safety__summary">
              <el-tag size="large">班次：{{ shiftLabel(safety.handover.value.shiftCode) }}</el-tag>
              <el-tag size="large" type="info">在院患者：{{ safety.handover.value.patientCount }}</el-tag>
              <el-tag size="large" type="danger">重点关注：{{ safety.handover.value.criticalCount }}</el-tag>
              <span class="safety__muted">生成时间：{{ fmtDateTime(safety.handover.value.generatedAt) }}</span>
            </div>

            <el-empty v-if="safety.handover.value.items.length === 0" description="当前班次暂无交接患者" />

            <el-card
              v-for="item in safety.handover.value.items"
              :key="item.encounterId"
              class="safety__card"
              shadow="never"
            >
              <template #header>
                <div class="safety__card-head">
                  <strong class="safety__patient-title">
                    {{ item.bedCode ? `${item.bedCode}床` : '床位待定' }} · {{ item.patientName || '姓名未记录' }} · <span class="calm-mono">{{ item.inpatientNo }}</span>
                  </strong>
                  <div class="safety__tags">
                    <el-tag
                      v-for="flag in item.highRiskFlags"
                      :key="flag"
                      type="danger"
                      size="small"
                    >
                      {{ flagLabel(flag) }}
                    </el-tag>
                    <el-tag
                      v-for="warning in extractAllergyWarnings(item)"
                      :key="warning"
                      type="danger"
                      effect="dark"
                      size="small"
                    >
                      {{ sanitizeDisplayText(warning) }}
                    </el-tag>
                  </div>
                </div>
              </template>
              <div class="sbar">
                <div class="sbar__row">
                  <span class="sbar__label sbar__label--s">S 现状</span>
                  <span class="sbar__text" :class="{ 'safety__warning-text': isAllergyWarningText(item.situation) }">
                    {{ sanitizeDisplayText(item.situation) }}
                  </span>
                </div>
                <div class="sbar__row">
                  <span class="sbar__label sbar__label--b">B 背景</span>
                  <span class="sbar__text" :class="{ 'safety__warning-text': isAllergyWarningText(item.background) }">
                    {{ sanitizeDisplayText(item.background) }}
                  </span>
                </div>
                <div class="sbar__row">
                  <span class="sbar__label sbar__label--a">A 评估</span>
                  <span class="sbar__text">{{ sanitizeDisplayText(item.assessment) }}</span>
                </div>
                <div class="sbar__row">
                  <span class="sbar__label sbar__label--r">R 建议</span>
                  <span class="sbar__text">{{ sanitizeDisplayText(item.recommendation) }}</span>
                </div>
              </div>
              <div class="safety__section">
                <span class="safety__section-title">待办任务</span>
                <div class="safety__section-tags">
                  <el-tag v-for="task in item.pendingTasks" :key="task" type="warning" size="small">
                    {{ sanitizeDisplayText(task) }}
                  </el-tag>
                  <span v-if="item.pendingTasks.length === 0" class="safety__muted">无</span>
                </div>
              </div>
              <div class="safety__section">
                <span class="safety__section-title">告警</span>
                <div class="safety__section-tags">
                  <el-tag v-for="alert in item.alerts" :key="alert" type="danger" size="small">
                    {{ sanitizeDisplayText(alert) }}
                  </el-tag>
                  <span v-if="item.alerts.length === 0" class="safety__muted">无</span>
                </div>
              </div>
            </el-card>
          </template>
        </div>
      </el-tab-pane>
    </el-tabs>
    </section>

    <el-dialog v-model="ackDialogOpen" title="危急值签收处置" width="500px">
      <el-form label-position="top">
        <el-form-item label="患者/床位">
          <span>{{ ackTarget?.bedCode || '床位待定' }} · {{ ackTarget?.inpatientNo }}</span>
        </el-form-item>
        <el-form-item label="危急值">
          <span>{{ ackTarget?.itemName }} {{ ackTarget?.valueText }}</span>
        </el-form-item>
        <el-form-item label="处置说明" required>
          <el-input
            v-model="actionNote"
            type="textarea"
            :rows="4"
            maxlength="1000"
            show-word-limit
            placeholder="填写已执行的处置措施与复查计划"
          />
        </el-form-item>
        <el-form-item label="记录版本">
          <span>{{ ackTarget?.version }}</span>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="ackDialogOpen = false">取消</el-button>
        <el-button
          type="primary"
          :loading="safety.acking.value"
          :disabled="safety.acking.value"
          @click="confirmAck"
        >
          确认签收
        </el-button>
      </template>
    </el-dialog>
  </AppShell>
</template>

<style scoped>
.safety__hero {
  display: grid;
  gap: 12px;
  margin-bottom: 16px;
}

.safety__toolbar,
.safety__filters,
.safety__summary,
.safety__card-head,
.safety__tags {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.safety__toolbar {
  justify-content: space-between;
}

.safety__ward {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
  min-width: 0;
}

.safety__ward-select {
  width: 240px;
}

.safety__refresh-hint {
  color: var(--muted);
  font-size: 12px;
}

.safety__banner {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
  padding: 16px 20px;
  border-radius: var(--radius-lg);
  background: var(--success-soft);
  border: 1px solid color-mix(in oklch, var(--success) 25%, var(--border));
}

.safety__banner.is-alert {
  background: var(--danger-soft);
  border-color: color-mix(in oklch, var(--danger) 32%, var(--border));
}

.safety__banner-main {
  display: grid;
  gap: 4px;
  min-width: 0;
}

.safety__banner-main strong {
  display: block;
  font-size: 17px;
  color: var(--fg);
  line-height: 1.35;
}

.safety__banner.is-alert .safety__banner-main strong {
  color: var(--danger);
}

.safety__banner-main span {
  color: var(--muted);
  font-size: 13px;
  line-height: 1.5;
}

.safety__banner-stats {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 18px;
  font-size: 13px;
  color: var(--muted);
  white-space: nowrap;
}

.safety__banner-stats b {
  font-family: var(--font-mono);
  font-variant-numeric: tabular-nums;
  font-size: 20px;
  color: var(--fg);
}

.safety__alert {
  margin-bottom: 12px;
  border-radius: var(--radius-md);
}

.safety__acked-text {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.safety__inline-tag,
.safety__inline-action {
  margin-left: 0;
}

.safety__tabs-card {
  padding: 4px 0 8px;
}

.safety__tabs :deep(.el-tabs__header) {
  margin: 0 0 14px;
  padding: 0 20px;
}

.safety__tabs :deep(.el-tabs__content) {
  padding: 0 20px;
}

.safety__filters {
  margin-bottom: 14px;
}

.safety__filter-status {
  width: 140px;
}

.safety__filter-source,
.safety__filter-shift {
  width: 130px;
}

.safety__summary {
  margin-bottom: 12px;
  padding: 12px 14px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface-subtle, var(--bg));
}

.safety__value {
  font-weight: 600;
  color: var(--danger);
  font-size: 15px;
}

.safety__muted {
  color: var(--muted);
  font-size: 12px;
}

.safety__status-group {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px;
}

.safety__card {
  margin-bottom: 14px;
  border-radius: var(--radius-lg);
}

.safety__card :deep(.el-card__header) {
  background: var(--surface-subtle, var(--bg));
}

.safety__patient-title {
  font-size: 14px;
  line-height: 1.45;
}

.safety__tags {
  gap: 6px;
}

.sbar {
  display: grid;
  gap: 0;
  margin-bottom: 14px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  overflow: hidden;
  background: var(--surface);
}

.sbar__row {
  display: grid;
  grid-template-columns: 82px minmax(0, 1fr);
  gap: 12px;
  align-items: start;
  padding: 10px 12px;
  line-height: 1.6;
  border-bottom: 1px solid var(--border);
}

.sbar__row:last-child {
  border-bottom: none;
}

.sbar__label {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 24px;
  padding: 0 8px;
  border-radius: 6px;
  font-family: var(--font-mono);
  font-variant-numeric: tabular-nums;
  font-size: 12px;
  font-weight: 600;
  line-height: 1;
  white-space: nowrap;
  background: var(--accent-soft);
  color: var(--accent);
}

.sbar__label--b {
  background: var(--info-soft);
  color: var(--info);
}

.sbar__label--a {
  background: var(--warning-soft);
  color: var(--warning);
}

.sbar__label--r {
  background: var(--success-soft);
  color: var(--success);
}

.sbar__text {
  min-width: 0;
  color: var(--fg);
  font-size: 13px;
  line-height: 1.6;
  word-break: break-word;
}

.safety__warning-text {
  color: var(--danger);
  font-weight: 700;
}

.safety__section {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px dashed var(--border);
}

.safety__section-title {
  flex: 0 0 auto;
  min-width: 60px;
  font-size: 12px;
  font-weight: 600;
  color: var(--muted);
  line-height: 24px;
}

.safety__section-tags {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 6px;
  min-width: 0;
}

.safety__tabs :deep(.el-button:focus-visible),
.safety__toolbar :deep(.el-select__wrapper):focus-within,
:deep(.el-dialog .el-button:focus-visible) {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

@media (max-width: 768px) {
  .safety__toolbar {
    align-items: flex-start;
  }

  .safety__ward,
  .safety__ward-select {
    width: 100%;
    flex: 1 1 100%;
  }

  .safety__banner {
    flex-direction: column;
    align-items: flex-start;
    padding: 14px 16px;
  }

  .safety__banner-stats {
    gap: 8px 14px;
  }

  .safety__tabs :deep(.el-tabs__header),
  .safety__tabs :deep(.el-tabs__content) {
    padding: 0 12px;
  }

  .safety__filters :deep(.el-select),
  .safety__filters :deep(.el-date-editor) {
    flex: 1 1 140px;
    width: auto !important;
    min-width: 0;
  }

  .safety__filters :deep(.el-button) {
    flex: 1 1 auto;
    margin-left: 0;
  }

  .sbar__row {
    grid-template-columns: minmax(0, 1fr);
    gap: 6px;
    padding: 10px;
  }

  .sbar__label {
    justify-self: start;
  }

  .safety__section {
    flex-direction: column;
    gap: 6px;
  }

  .safety__section-title {
    line-height: 1.3;
  }
}

@media (prefers-reduced-motion: reduce) {
  .safety__tabs :deep(.el-tabs__item) {
    transition: none;
  }
}
</style>
