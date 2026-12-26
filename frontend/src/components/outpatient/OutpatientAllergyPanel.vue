<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { allergyActionLabel, allergySeverityLabel, allergyTypeLabel, fmtDateTime, labelOf } from '@/utils/labels'
import { ElMessage } from 'element-plus'
import type { AllergyItemView } from '@/api/allergy'
import type { AllergyStation } from '@/composables/useAllergy'
import { useRolePermissions } from '@/composables/useRolePermissions'

const props = withDefaults(defineProps<{
  station: AllergyStation
  registrationId: string
  patientId: string
  managedContext?: boolean
}>(), {
  managedContext: false,
})

const emit = defineEmits<{
  (e: 'update:patientId', value: string): void
}>()

const { canReviewAllergy, canViewAllergy } = useRolePermissions()
const currentPatientId = computed({
  get: () => props.patientId,
  set: (value: string) => emit('update:patientId', value),
})
const createForm = reactive({
  allergyType: 'DRUG',
  allergenName: '',
  reaction: '',
  severity: 'MODERATE',
})
const reviewForm = reactive({
  version: 0,
  decision: 'CONFIRMED',
  allergyId: '',
  reason: '',
})
const updateOpen = ref(false)
const updateTarget = ref<AllergyItemView | null>(null)
const updateForm = reactive({
  version: 0,
  allergyType: '',
  allergenName: '',
  reaction: '',
  severity: '',
})
const historyPage = ref(1)
const historySize = ref(10)
const historyTotal = ref(0)
const reviewLoading = ref(false)
const reviewLoadingId = ref('')

watch([() => props.patientId, () => props.registrationId], () => {
  if (!props.managedContext) {
    props.station.resetContext()
  }
  reviewForm.version = 0
  reviewForm.allergyId = ''
  reviewForm.reason = ''
  updateOpen.value = false
  updateTarget.value = null
  historyPage.value = 1
  historyTotal.value = 0
  createForm.allergenName = ''
  createForm.reaction = ''
}, { flush: 'sync' })

const excludedItems = computed(() =>
  (props.station.profile.value?.items ?? []).filter((item) => item.status === 'EXCLUDED'))
const reviewableItems = computed(() => props.station.profile.value?.items ?? [])
const profileVersion = computed(() => props.station.profile.value?.version ?? 0)
const statusLabel = computed(() => {
  const status = props.station.profile.value?.allergyStatus
  if (!status) {
    return '未加载'
  }
  if (status === 'UNKNOWN') {
    return '未知（未核实）'
  }
  if (status === 'NONE_KNOWN') {
    return '无已知过敏'
  }
  if (status === 'HAS_ALLERGY') {
    return '有已知过敏'
  }
  return '未知状态'
})

async function loadAll() {
  const pid = currentPatientId.value.trim()
  if (!pid) {
    ElMessage.warning('请先从候诊队列选择患者')
    return
  }
  const contextRegistrationId = props.registrationId
  try {
    const loaded = await props.station.loadProfile(pid, {
      purpose: 'OUTPATIENT',
      registrationId: contextRegistrationId,
    })
    if (
      !loaded
      || currentPatientId.value.trim() !== pid
      || props.registrationId !== contextRegistrationId
      || props.station.profile.value?.patientId !== pid
    ) {
      return
    }
    reviewForm.version = loaded.version
    const page = await props.station.loadHistory(pid, {
      purpose: 'OUTPATIENT',
      registrationId: contextRegistrationId,
      page: historyPage.value,
      size: historySize.value,
    })
    if (
      page
      && currentPatientId.value.trim() === pid
      && props.registrationId === contextRegistrationId
    ) {
      historyTotal.value = page.total ?? props.station.history.value.length
    }
  } catch {
    // errorMessage 保留在 composable
  }
}

async function submitCreate() {
  if (!canReviewAllergy.value) {
    return
  }
  const pid = currentPatientId.value.trim()
  if (!pid) {
    ElMessage.warning('请先从候诊队列选择患者')
    return
  }
  if (!createForm.allergenName.trim()) {
    ElMessage.warning('请填写过敏原名称')
    return
  }
  try {
    await props.station.createAllergy(pid, {
      allergyType: createForm.allergyType,
      allergenName: createForm.allergenName.trim(),
      reaction: createForm.reaction.trim() || null,
      severity: createForm.severity,
      purpose: 'OUTPATIENT',
      registrationId: props.registrationId,
    })
    ElMessage.success('过敏记录已提交')
    createForm.allergenName = ''
    createForm.reaction = ''
    await loadAll()
  } catch {
    // 错误提示由 composable 保留
  }
}

async function submitReview() {
  if (!canReviewAllergy.value) {
    return
  }
  const pid = currentPatientId.value.trim()
  if (!pid) {
    return
  }
  if (reviewForm.decision !== 'NONE_KNOWN' && !reviewForm.allergyId.trim()) {
    ElMessage.warning('请选择待复核的过敏明细')
    return
  }
  reviewLoading.value = true
  try {
    await props.station.reviewAllergy(pid, {
      version: profileVersion.value,
      decision: reviewForm.decision,
      allergyId: reviewForm.decision === 'NONE_KNOWN' ? null : reviewForm.allergyId.trim(),
      reason: reviewForm.reason.trim() || null,
      purpose: 'OUTPATIENT',
      registrationId: props.registrationId,
    })
    ElMessage.success(
      reviewForm.decision === 'CONFIRMED'
        ? '过敏已确认'
        : reviewForm.decision === 'EXCLUDED'
          ? '过敏已排除'
          : reviewForm.decision === 'NONE_KNOWN'
            ? '已确认无已知过敏'
            : '复核已提交',
    )
    reviewForm.reason = ''
    reviewForm.allergyId = ''
    await loadAll()
  } catch {
    ElMessage.error(props.station.errorMessage.value || '复核失败')
  } finally {
    reviewLoading.value = false
  }
}

/**
 * 行内确认/排除/撤回：自动带入该行过敏明细 ID 并直接调用复核接口生效，
 * 成功 toast + 刷新档案（submitReview 内 loadAll），失败 toast 报错，
 * 不再只是把 ID 填进下方复核表单等二次提交。
 */
async function inlineReview(item: AllergyItemView, decision: string) {
  if (!canReviewAllergy.value || reviewLoading.value) {
    return
  }
  reviewForm.allergyId = item.allergyId
  reviewForm.decision = decision
  reviewLoadingId.value = item.allergyId
  try {
    await submitReview()
  } finally {
    reviewLoadingId.value = ''
  }
}

function openUpdate(item: AllergyItemView) {
  updateTarget.value = item
  updateForm.version = profileVersion.value
  updateForm.allergyType = item.allergyType
  updateForm.allergenName = item.allergenName
  updateForm.reaction = item.reaction ?? ''
  updateForm.severity = item.severity
  updateOpen.value = true
}

async function submitUpdate() {
  if (!canReviewAllergy.value || !updateTarget.value) {
    return
  }
  const pid = currentPatientId.value.trim()
  try {
    await props.station.updateAllergy(pid, updateTarget.value.allergyId, {
      version: profileVersion.value,
      allergyType: updateForm.allergyType,
      allergenName: updateForm.allergenName.trim(),
      reaction: updateForm.reaction.trim() || null,
      severity: updateForm.severity,
      purpose: 'OUTPATIENT',
      registrationId: props.registrationId,
    })
    ElMessage.success('过敏记录已更正')
    updateOpen.value = false
  } catch {
    ElMessage.error(props.station.errorMessage.value || '更正失败')
  }
}

async function loadHistoryPage(page: number) {
  historyPage.value = page
  const pid = currentPatientId.value.trim()
  if (!pid) {
    return
  }
  const contextRegistrationId = props.registrationId
  try {
    const result = await props.station.loadHistory(pid, {
      purpose: 'OUTPATIENT',
      registrationId: contextRegistrationId,
      page: historyPage.value,
      size: historySize.value,
    })
    if (
      result
      && currentPatientId.value.trim() === pid
      && props.registrationId === contextRegistrationId
    ) {
      historyTotal.value = result.total ?? props.station.history.value.length
    }
  } catch {
    // 错误提示保留
  }
}
</script>

<template>
  <div class="outpatient-panel calm-panel">
    <el-alert
      v-if="station.errorMessage.value"
      type="error"
      :closable="false"
      show-icon
      :title="station.errorMessage.value"
    />
    <div class="panel-toolbar">
      <span class="context-chip">当前患者：{{ currentPatientId || '未选择（从候诊队列选择）' }}</span>
      <el-button
        type="primary"
        :loading="station.loading.value"
        :disabled="!canViewAllergy"
        @click="loadAll"
      >
        加载过敏档案
      </el-button>
      <el-tag :type="station.isAllergyUnknown.value ? 'danger' : station.profile.value?.allergyStatus === 'HAS_ALLERGY' ? 'warning' : 'success'">
        {{ statusLabel }} · v{{ profileVersion }}
      </el-tag>
    </div>

    <el-alert
      v-if="station.isAllergyUnknown.value"
      type="error"
      :closable="false"
      show-icon
      title="过敏史未核实，禁开正式处方"
      description="当前患者过敏档案尚未核实，请先核实或复核后再开具处方。"
    />
    <el-alert
      v-else-if="station.profile.value?.allergyStatus === 'HAS_ALLERGY'"
      type="warning"
      :closable="false"
      show-icon
      title="存在已知过敏史，请核对禁用药物"
    />
    <el-alert
      v-else-if="station.profile.value?.allergyStatus === 'NONE_KNOWN'"
      type="success"
      :closable="false"
      show-icon
      title="无已知过敏（已核实）"
    />

    <div class="grid-2">
      <el-card shadow="never" header="已确认过敏明细">
        <el-table :data="station.confirmedItems.value" border size="small">
          <el-table-column prop="allergenName" label="过敏原" />
          <el-table-column label="类型" width="90"><template #default="{ row }">{{ allergyTypeLabel(row.allergyType) }}</template></el-table-column>
          <el-table-column prop="reaction" label="反应" />
          <el-table-column label="严重度" width="100"><template #default="{ row }">{{ allergySeverityLabel(row.severity) }}</template></el-table-column>
          <el-table-column label="记录时间" width="150"><template #default="{ row }">{{ fmtDateTime(row.createdAt) }}</template></el-table-column>
          <el-table-column label="操作" width="170">
            <template #default="{ row }">
              <el-button size="small" :loading="reviewLoadingId === row.allergyId" :disabled="!canReviewAllergy || reviewLoading" @click="inlineReview(row, 'PENDING')">撤回</el-button>
              <el-button size="small" :disabled="!canReviewAllergy" @click="openUpdate(row)">更正</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-card>
      <el-card shadow="never" header="待核 / 排除明细">
        <el-table :data="station.pendingItems.value" border size="small">
          <el-table-column prop="allergenName" label="待核过敏原" />
          <el-table-column label="类型" width="90"><template #default="{ row }">{{ allergyTypeLabel(row.allergyType) }}</template></el-table-column>
          <el-table-column prop="reaction" label="反应" />
          <el-table-column label="严重度" width="90"><template #default="{ row }">{{ allergySeverityLabel(row.severity) }}</template></el-table-column>
          <el-table-column label="记录时间" width="150"><template #default="{ row }">{{ fmtDateTime(row.createdAt) }}</template></el-table-column>
          <el-table-column label="操作" width="180">
            <template #default="{ row }">
              <el-button size="small" type="success" :loading="reviewLoadingId === row.allergyId" :disabled="!canReviewAllergy || reviewLoading" @click="inlineReview(row, 'CONFIRMED')">确认</el-button>
              <el-button size="small" type="warning" :loading="reviewLoadingId === row.allergyId" :disabled="!canReviewAllergy || reviewLoading" @click="inlineReview(row, 'EXCLUDED')">排除</el-button>
              <el-button size="small" :disabled="!canReviewAllergy" @click="openUpdate(row)">更正</el-button>
            </template>
          </el-table-column>
        </el-table>
        <el-table :data="excludedItems" border size="small" style="margin-top: 8px">
          <el-table-column prop="allergenName" label="已排除过敏原" />
          <el-table-column prop="reaction" label="反应" />
          <el-table-column label="记录时间" width="150"><template #default="{ row }">{{ fmtDateTime(row.createdAt) }}</template></el-table-column>
        </el-table>
      </el-card>
    </div>

    <el-card shadow="never" header="医护录入">
      <div class="panel-toolbar">
        <el-select v-model="createForm.allergyType" style="width: 120px">
          <el-option label="药物" value="DRUG" />
          <el-option label="食物" value="FOOD" />
          <el-option label="其他" value="OTHER" />
        </el-select>
        <el-input v-model="createForm.allergenName" placeholder="过敏原名称" style="width: 180px" />
        <el-input v-model="createForm.reaction" placeholder="过敏反应" style="width: 200px" />
        <el-select v-model="createForm.severity" style="width: 130px">
          <el-option label="轻" value="MILD" />
          <el-option label="中" value="MODERATE" />
          <el-option label="重" value="SEVERE" />
          <el-option label="未知" value="UNKNOWN" />
        </el-select>
        <el-button
          type="primary"
          :disabled="!canReviewAllergy || station.submitting.value"
          @click="submitCreate"
        >
          提交过敏记录
        </el-button>
      </div>
    </el-card>

    <el-card shadow="never" header="复核与更正">
      <div class="panel-toolbar">
        <el-select v-model="reviewForm.decision" style="width: 150px">
          <el-option label="确认" value="CONFIRMED" />
          <el-option label="排除" value="EXCLUDED" />
          <el-option label="无已知过敏" value="NONE_KNOWN" />
          <el-option label="撤回复核" value="PENDING" />
        </el-select>
        <el-select
          v-model="reviewForm.allergyId"
          placeholder="选择过敏明细"
          clearable
          :disabled="reviewForm.decision === 'NONE_KNOWN'"
          style="width: 220px"
        >
          <el-option
            v-for="item in reviewableItems"
            :key="item.allergyId"
            :label="`${item.allergenName}（${labelOf(item.status)}）`"
            :value="item.allergyId"
          />
        </el-select>
        <el-input v-model="reviewForm.reason" placeholder="复核说明" style="width: 220px" />
        <el-button
          type="primary"
          :loading="reviewLoading"
          :disabled="!canReviewAllergy || station.submitting.value"
          @click="submitReview"
        >
          提交复核
        </el-button>
      </div>
    </el-card>

    <el-card shadow="never" header="过敏审计历史">
      <el-table :data="station.history.value" border size="small">
        <el-table-column prop="profileVersion" label="档案版本" width="100" />
        <el-table-column label="动作" width="160">
          <template #default="{ row }">{{ allergyActionLabel(row.action) }}</template>
        </el-table-column>
        <el-table-column label="操作人" width="120">
          <template #default="{ row }">{{ row.actorName || (row.actorUserId ? '医护人员' : '系统') }}</template>
        </el-table-column>
        <el-table-column prop="reason" label="原因" />
        <el-table-column label="时间" width="160"><template #default="{ row }">{{ fmtDateTime(row.createdAt) }}</template></el-table-column>
      </el-table>
      <el-pagination
        style="margin-top: 8px"
        layout="total, prev, pager, next"
        :total="historyTotal || station.history.value.length"
        :page-size="historySize"
        :current-page="historyPage"
        @current-change="loadHistoryPage"
      />
    </el-card>

    <el-dialog v-model="updateOpen" title="更正过敏明细" width="480px">
      <el-form label-width="80px">
        <el-form-item label="过敏原">
          <el-input v-model="updateForm.allergenName" />
        </el-form-item>
        <el-form-item label="类型">
          <el-select v-model="updateForm.allergyType">
            <el-option label="药物" value="DRUG" />
            <el-option label="食物" value="FOOD" />
            <el-option label="其他" value="OTHER" />
          </el-select>
        </el-form-item>
        <el-form-item label="反应">
          <el-input v-model="updateForm.reaction" />
        </el-form-item>
        <el-form-item label="严重度">
          <el-select v-model="updateForm.severity">
            <el-option label="轻" value="MILD" />
            <el-option label="中" value="MODERATE" />
            <el-option label="重" value="SEVERE" />
            <el-option label="未知" value="UNKNOWN" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="updateOpen = false">取消</el-button>
        <el-button type="primary" :disabled="!canReviewAllergy" @click="submitUpdate">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.outpatient-panel { display: flex; flex-direction: column; gap: 16px; }
.panel-toolbar { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.grid-2 { display: grid; grid-template-columns: repeat(auto-fit, minmax(520px, 1fr)); gap: 14px; }
.calm-panel :deep(.el-card) {
  border-color: var(--border);
  border-radius: var(--radius-lg);
  box-shadow: none;
  background: var(--surface);
}
.calm-panel :deep(.el-card__header) {
  padding: 14px 18px;
  border-bottom-color: var(--border);
  color: var(--fg);
  font-size: 14px;
  font-weight: 600;
}
.calm-panel :deep(.el-card__body) { padding: 14px 18px 18px; }
.calm-panel :deep(.el-table th) {
  background: var(--fg-soft);
  color: var(--muted);
  font-size: 11px;
  font-weight: 600;
}
.calm-panel :deep(.el-tag) { border-radius: 999px; }
.calm-panel :deep(.el-alert) { border-radius: 8px; }
.calm-panel :deep(.el-pagination) { font-family: var(--font-mono); }
</style>
