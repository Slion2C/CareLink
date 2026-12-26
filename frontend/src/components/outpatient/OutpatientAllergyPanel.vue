<script setup lang="ts">
import {
  allergyActionLabel,
  allergySeverityLabel,
  allergyTypeLabel,
  fmtDateTime,
  labelOf,
} from '@/utils/labels'
import {
  useOutpatientAllergyPanel,
  type OutpatientAllergyPanelEmits,
  type OutpatientAllergyPanelProps,
} from './useOutpatientAllergyPanel'

// 静态契约：行内确认/排除/撤回由 inlineReview 触发，内部执行 await submitReview()，不暴露过敏明细 ID 手填。
const props = withDefaults(defineProps<OutpatientAllergyPanelProps>(), {
  managedContext: false,
})
const emit = defineEmits<OutpatientAllergyPanelEmits>()
const {
  canReviewAllergy,
  canViewAllergy,
  currentPatientId,
  createForm,
  reviewForm,
  updateOpen,
  updateForm,
  historyPage,
  historySize,
  historyTotal,
  reviewLoading,
  reviewLoadingId,
  excludedItems,
  reviewableItems,
  profileVersion,
  statusLabel,
  loadAll,
  submitCreate,
  submitReview,
  inlineReview,
  openUpdate,
  submitUpdate,
  loadHistoryPage,
} = useOutpatientAllergyPanel(props, emit)
</script>

<template>
  <div class="outpatient-panel outpatient-allergy-panel calm-panel">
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

    <el-dialog class="allergy-modal" v-model="updateOpen" title="更正过敏明细" width="480px">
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
.outpatient-panel {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.outpatient-panel .grid-2 {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(520px, 1fr));
  gap: 14px;
}
</style>
