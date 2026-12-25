<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { fmtDateTime, labelOf, sanitizeDisplayText } from '@/utils/labels'
import dayjs from 'dayjs'
import { useRouter } from 'vue-router'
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

onMounted(async () => {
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
    <div class="safety__toolbar">
      <el-select
        :model-value="selectedWardId"
        placeholder="选择病区"
        style="width: 240px"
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

    <el-alert
      v-if="safety.errorMessage.value"
      :title="safety.errorMessage.value"
      type="error"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
    />

    <el-alert
      v-if="lastAcked"
      type="success"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
    >
      <template #title>
        危急值 {{ lastAcked.alertNo }} 已签收，自动生成病程草稿
        <el-tag v-if="lastAcked.linkedEmrRecordId" type="success" size="small" style="margin-left: 8px">已生成病程草稿</el-tag>
        <el-button
          v-if="lastAcked.linkedEmrRecordId"
          link
          type="primary"
          style="margin-left: 8px"
          @click="openEmrDraft(lastAcked)"
        >
          查看病程草稿
        </el-button>
      </template>
    </el-alert>

    <div class="safety__banner" :class="{ 'is-alert': unackedCount > 0 }">
      <div class="safety__banner-main">
        <strong>{{ unackedCount > 0 ? `有 ${unackedCount} 条危急值未签收` : '当前无未签收危急值' }}</strong>
        <span>{{ escalatedCount > 0 ? `其中 ${escalatedCount} 条已超时升级，请立即处置` : '危急值上报后需在处置截止前签收并记录处置' }}</span>
      </div>
      <div class="safety__banner-stats">
        <span>未签收 <b>{{ unackedCount }}</b></span>
        <span>已升级 <b>{{ escalatedCount }}</b></span>
        <span>已闭环 <b>{{ closedCount }}</b></span>
      </div>
    </div>
    <el-tabs v-model="activeTab">
      <el-tab-pane label="危急值队列与处置" name="critical">
        <div class="safety__filters">
          <el-select v-model="criticalFilter.status" clearable placeholder="状态" style="width: 140px" @change="reloadAlerts">
            <el-option label="待签收" value="UNACKED" />
            <el-option label="已签收" value="ACKED" />
            <el-option label="已闭环" value="CLOSED" />
          </el-select>
          <el-select v-model="criticalFilter.sourceType" clearable placeholder="来源" style="width: 130px" @change="reloadAlerts">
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
              <div class="safety__value">{{ row.valueText }}</div>
              <div v-if="row.refRange" class="safety__muted">参考范围：{{ row.refRange }}</div>
            </template>
          </el-table-column>
          <el-table-column label="上报时间" min-width="160"><template #default="{ row }">{{ fmtDateTime(row.reportedAt) }}</template></el-table-column>
          <el-table-column label="处置截止" min-width="160"><template #default="{ row }">{{ fmtDateTime(row.deadlineAt) }}</template></el-table-column>
          <el-table-column label="状态" width="120">
            <template #default="{ row }">
              <el-tag :type="statusTagType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
              <el-tag v-if="row.escalated" type="danger" size="small" style="margin-left: 4px">已升级</el-tag>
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
          <el-select v-model="shiftCode" style="width: 130px" @change="reloadHandover">
            <el-option label="白班" value="DAY" />
            <el-option label="小夜班" value="EVENING" />
            <el-option label="大夜班" value="NIGHT" />
          </el-select>
          <el-date-picker
            v-model="handoverDate"
            type="date"
            value-format="YYYY-MM-DD"
            placeholder="业务日期"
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
                  <strong>{{ item.bedCode ? `${item.bedCode}床` : '床位待定' }} · {{ item.patientName || '姓名未记录' }} · {{ item.inpatientNo }}</strong>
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
                  <span class="sbar__label">S 现状</span>
                  <span :class="{ 'safety__warning-text': isAllergyWarningText(item.situation) }">
                    {{ sanitizeDisplayText(item.situation) }}
                  </span>
                </div>
                <div class="sbar__row">
                  <span class="sbar__label">B 背景</span>
                  <span :class="{ 'safety__warning-text': isAllergyWarningText(item.background) }">
                    {{ sanitizeDisplayText(item.background) }}
                  </span>
                </div>
                <div class="sbar__row">
                  <span class="sbar__label">A 评估</span>
                  <span>{{ sanitizeDisplayText(item.assessment) }}</span>
                </div>
                <div class="sbar__row">
                  <span class="sbar__label">R 建议</span>
                  <span>{{ sanitizeDisplayText(item.recommendation) }}</span>
                </div>
              </div>
              <div class="safety__section">
                <span class="safety__section-title">待办任务</span>
                <el-tag v-for="task in item.pendingTasks" :key="task" type="warning" size="small" style="margin: 2px 4px 2px 0">
                  {{ sanitizeDisplayText(task) }}
                </el-tag>
                <span v-if="item.pendingTasks.length === 0" class="safety__muted">无</span>
              </div>
              <div class="safety__section">
                <span class="safety__section-title">告警</span>
                <el-tag v-for="alert in item.alerts" :key="alert" type="danger" size="small" style="margin: 2px 4px 2px 0">
                  {{ sanitizeDisplayText(alert) }}
                </el-tag>
                <span v-if="item.alerts.length === 0" class="safety__muted">无</span>
              </div>
            </el-card>
          </template>
        </div>
      </el-tab-pane>
    </el-tabs>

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

.safety__toolbar,
.safety__filters,
.safety__summary {
  margin-bottom: 12px;
}

.safety__value {
  font-weight: 600;
  color: var(--danger);
}

.safety__muted {
  color: var(--muted);
  font-size: 12px;
}

.safety__card {
  margin-bottom: 12px;
}

.sbar {
  display: grid;
  gap: 8px;
  margin-bottom: 12px;
}

.sbar__row {
  display: grid;
  grid-template-columns: 72px 1fr;
  gap: 8px;
  line-height: 1.6;
}

.sbar__label {
  font-weight: 650;
  color: var(--muted);
}

.safety__warning-text {
  color: var(--danger);
  font-weight: 600;
}

.safety__section {
  margin-top: 6px;
}

.safety__section-title {
  display: inline-block;
  min-width: 72px;
  font-weight: 650;
  color: var(--muted);
}

.safety__banner { display:flex; justify-content:space-between; align-items:center; gap:16px; padding:16px 20px; margin-bottom:16px; border-radius:14px; background:#eef7f0; border:1px solid #cfe6d4; }
.safety__banner.is-alert { background:#fdf0ef; border-color:#f3c2bd; }
.safety__banner-main strong { display:block; font-size:17px; }
.safety__banner.is-alert .safety__banner-main strong { color:#b3261e; }
.safety__banner-main span { color:#5f6b62; font-size:13px; }
.safety__banner-stats { display:flex; gap:18px; font-size:13px; color:#5f6b62; }
.safety__banner-stats b { font-size:20px; color:#1c2b21; }
</style>
