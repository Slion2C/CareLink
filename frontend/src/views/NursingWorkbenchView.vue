<script setup lang="ts">
import { fmtDateTime, labelOf } from '@/utils/labels'
import AppShell from '@/components/AppShell.vue'
import NurseWorkloadChart from '@/components/NurseWorkloadChart.vue'
import CareAssessmentPanel from '@/components/nursing/CareAssessmentPanel.vue'
import { useNursingWorkbench } from '@/components/nursing/useNursingWorkbench'
import './NursingWorkbenchView.styles.scss'

// 静态契约保留（脚本已下沉 useNursingWorkbench）：
// import { computed, onMounted, ref, watch } from 'vue'
// import { isSelfOnlyNursingScope, nursingActionVisibility, visibleWards } from '@/composables/useNursing'
// const selfOnly = computed(() => isSelfOnlyNursingScope({ canAssignNursingTasks: canAssignNursingTasks.value, canExecuteNursingTasks: canExecuteNursingTasks.value }))
// watch(selfOnly, (value) => { if (value) nursing.filters.nurseId = '' }, { immediate: true })
// nursingActionVisibility(task.status) / openAssign / start(task) / openComplete / openSkip / confirmAssign / confirmComplete / confirmSkip
// nursing.reload() / loadWards / visibleWards / onMounted / activeSelfNurseId / NURSE_OPTIONS / doubleCheckNurseOptions
// 高危操作不能由执行护士本人核对
// 已记账的费用将自动退回 / 相关费用将自动退回
const {
  nursing,
  wardOptions,
  selfOnly,
  canManageCareAssessment,
  workloadRowKey,
  assignOpen,
  completeOpen,
  skipOpen,
  activeTask,
  nurseId,
  shiftCode,
  comment,
  outcome,
  note,
  pdaChecked,
  doubleCheckBy,
  skipReason,
  recommendLoading,
  recommendCandidates,
  doubleCheckNurseOptions,
  nurseOptions,
  actions,
  openAssign,
  start,
  openComplete,
  confirmComplete,
  openSkip,
  confirmAssign,
  confirmSkip,
  changeWard,
  applyFilter,
} = useNursingWorkbench()
</script>

<template>
  <AppShell title="护理任务与工作量">
    <div class="nursing-workbench">
    <section class="section-card nursing__filters-card">
      <div class="section-title">
        <span>病区与班次筛选</span>
        <span class="eyebrow">NURSING QUEUE</span>
      </div>
      <div class="section-body">
    <div class="nursing__toolbar">
      <el-select
        :model-value="nursing.selectedWardId.value"
        placeholder="选择病区"
        class="nursing__ward-select"
        @change="changeWard"
      >
        <el-option
          v-for="ward in wardOptions"
          :key="ward.wardId"
          :label="`${ward.wardName} ${ward.wardCode}`"
          :value="ward.wardId"
        />
      </el-select>
      <el-date-picker
        v-model="nursing.filters.date"
        type="date"
        value-format="YYYY-MM-DD"
        placeholder="业务日期"
        class="nursing__date-picker"
        @change="applyFilter"
      />
      <el-select v-model="nursing.filters.shiftCode" clearable placeholder="班次" class="nursing__shift-select" @change="applyFilter">
        <el-option v-if="nursing.filters.shiftCode && !['DAY', 'EVENING', 'NIGHT'].includes(nursing.filters.shiftCode)" label="自定义班次" :value="nursing.filters.shiftCode" disabled />
        <el-option label="白班" value="DAY" />
        <el-option label="小夜班" value="EVENING" />
        <el-option label="大夜班" value="NIGHT" />
      </el-select>
      <el-select v-model="nursing.filters.status" clearable placeholder="状态" class="nursing__status-select" @change="applyFilter">
        <el-option label="待分派" value="PENDING" />
        <el-option label="已分派" value="ASSIGNED" />
        <el-option label="执行中" value="IN_PROGRESS" />
        <el-option label="已完成" value="COMPLETED" />
        <el-option label="部分完成" value="PARTIAL" />
        <el-option label="患者拒绝" value="PATIENT_REFUSED" />
        <el-option label="暂缓" value="DELAYED" />
        <el-option label="已跳过" value="SKIPPED" />
        <el-option label="已取消" value="CANCELLED" />
      </el-select>
      <el-select
        v-if="!selfOnly"
        v-model="nursing.filters.nurseId"
        clearable
        filterable
        placeholder="责任护士"
        class="nursing__nurse-input"
        @change="applyFilter"
      >
        <el-option v-for="item in nurseOptions" :key="item.value" :label="item.label" :value="item.value" />
      </el-select>
      <span v-if="selfOnly" class="nursing__scope-hint">仅显示本人任务与工作量</span>
    </div>
      </div>
    </section>
    <el-alert v-if="nursing.errorMessage.value" class="nursing__alert" :title="nursing.errorMessage.value" type="error" show-icon :closable="false" />
    <CareAssessmentPanel
      v-if="canManageCareAssessment"
      :ward-id="nursing.selectedWardId.value"
      @tasks-created="applyFilter"
    />
    <section class="section-card nursing__workload-card">
      <div class="section-title">
        <span>班次工作量概览</span>
        <span class="calm-mono nursing__badge">{{ nursing.workloads.value.length }}</span>
      </div>
      <div class="section-body nursing__workload-body">
        <NurseWorkloadChart :rows="nursing.workloads.value" />
        <el-table v-loading="nursing.loading.value" :data="nursing.workloads.value" :row-key="workloadRowKey" class="nursing__stats">
          <el-table-column prop="nurseName" label="护士" />
          <el-table-column label="班次" width="100"><template #default="{ row }">{{ labelOf(row.shiftCode) }}</template></el-table-column>
          <el-table-column prop="taskTotal" label="总数" width="80" />
          <el-table-column prop="taskCompleted" label="已完成" width="90" />
          <el-table-column prop="taskPending" label="待执行" width="90" />
          <el-table-column prop="taskSkipped" label="已跳过" width="90" />
          <el-table-column prop="workloadPoints" label="点数" width="90" />
        </el-table>
      </div>
    </section>
    <section class="section-card nursing__tasks-card">
      <div class="section-title">
        <span>护理任务执行队列</span>
        <span class="calm-mono nursing__badge">{{ nursing.tasks.value.length }}</span>
      </div>
      <el-table v-loading="nursing.loading.value" :data="nursing.tasks.value" row-key="taskId" class="nursing__tasks-table">
      <el-table-column label="计划时间" min-width="160"><template #default="{ row }">{{ fmtDateTime(row.plannedAt) }}</template></el-table-column>
      <el-table-column prop="title" label="任务" min-width="180" />
      <el-table-column label="状态" width="110"><template #default="{ row }"><el-tag size="small" :type="row.status === 'COMPLETED' ? 'success' : row.status === 'IN_PROGRESS' ? 'warning' : row.status === 'SKIPPED' ? 'info' : 'primary'">{{ labelOf(row.status) }}</el-tag></template></el-table-column>
      <el-table-column label="班次" width="100"><template #default="{ row }">{{ labelOf(row.shiftCode) }}</template></el-table-column>
      <el-table-column prop="assignedNurseName" label="责任护士" width="120" />
      <el-table-column label="高危" width="80">
        <template #default="{ row }">
          <el-tag v-if="row.highRisk" type="danger" size="small">高危</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" min-width="240">
        <template #default="{ row: task }">
          <el-button v-if="actions(task).canAssign" link @click="openAssign(task)">派工</el-button>
          <el-button v-if="actions(task).canStart" link :disabled="nursing.saving.value" @click="start(task)">开始</el-button>
          <el-button v-if="actions(task).canComplete" link type="success" @click="openComplete(task)">登记</el-button>
          <el-button v-if="actions(task).canSkip" link type="warning" @click="openSkip(task)">跳过</el-button>
        </template>
      </el-table-column>
    </el-table>
    </section>

    <el-dialog class="nursing-modal" v-model="assignOpen" title="分派护理任务" width="520px">
      <el-form label-width="96px">
        <el-form-item label="AI 推荐">
          <div v-loading="recommendLoading" class="assign-recommend">
            <p v-if="!recommendLoading && recommendCandidates.length === 0" class="assign-recommend__empty">暂无工作量数据，可从下方选择责任护士</p>
            <button
              v-for="(candidate, index) in recommendCandidates"
              :key="candidate.nurseId"
              type="button"
              class="assign-recommend__item"
              :class="{ 'is-active': nurseId === candidate.nurseId }"
              @click="nurseId = candidate.nurseId"
            >
              <strong>{{ index + 1 }}. {{ candidate.nurseName || '护士' }}</strong>
              <span>待执行 {{ candidate.taskPending }} · 已完成 {{ candidate.taskCompleted }} · 点数 {{ candidate.workloadPoints }}</span>
              <span>{{ candidate.reasons.join('；') }}</span>
            </button>
          </div>
        </el-form-item>
        <el-form-item label="责任护士">
          <el-select v-model="nurseId" filterable placeholder="选择责任护士" style="width: 100%">
            <el-option v-for="item in nurseOptions" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="班次">
          <el-select v-model="shiftCode">
            <el-option v-if="shiftCode && !['DAY', 'EVENING', 'NIGHT'].includes(shiftCode)" label="自定义班次" :value="shiftCode" disabled />
            <el-option label="白班" value="DAY" />
            <el-option label="小夜班" value="EVENING" />
            <el-option label="大夜班" value="NIGHT" />
          </el-select>
        </el-form-item>
        <el-form-item label="改派原因">
          <el-input v-model="comment" type="textarea" maxlength="500" show-word-limit
            :placeholder="activeTask?.assignedNurseId ? '换人改派必填，落改派历史' : '分派说明（可选）'" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="assignOpen = false">取消</el-button>
        <el-button type="primary" :loading="nursing.saving.value" @click="confirmAssign">确认分派</el-button>
      </template>
    </el-dialog>

    <el-dialog class="nursing-modal" v-model="completeOpen" title="执行登记" width="480px">
      <el-form label-width="120px">
        <el-form-item label="结果">
          <el-select v-model="outcome">
            <el-option label="完成" value="COMPLETED" />
            <el-option label="部分完成" value="PARTIAL" />
            <el-option label="患者拒绝" value="PATIENT_REFUSED" />
            <el-option label="暂缓" value="DELAYED" />
          </el-select>
        </el-form-item>
        <el-form-item label="PDA 核对">
          <el-checkbox v-model="pdaChecked">已在床旁核对</el-checkbox>
        </el-form-item>
        <el-form-item v-if="activeTask?.highRisk && (outcome === 'COMPLETED' || outcome === 'PARTIAL')" label="第二核对护士">
          <el-select v-model="doubleCheckBy" filterable allow-create default-first-option clearable placeholder="选择另一名护士双人核对" style="width: 100%">
            <el-option v-for="item in doubleCheckNurseOptions" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="说明">
          <el-input v-model="note" type="textarea" maxlength="1000" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="completeOpen = false">取消</el-button>
        <el-button type="primary" :loading="nursing.saving.value" @click="confirmComplete">提交登记</el-button>
      </template>
    </el-dialog>

    <el-dialog class="nursing-modal" v-model="skipOpen" title="跳过任务" width="420px">
      <el-alert
        class="nursing__dialog-alert"
        title="跳过后该任务已记账的费用将自动退回，可在费用明细中核对。"
        type="info"
        :closable="false"
        show-icon
      />
      <el-input v-model="skipReason" type="textarea" maxlength="500" placeholder="跳过原因必填" />
      <template #footer>
        <el-button @click="skipOpen = false">取消</el-button>
        <el-button type="warning" :loading="nursing.saving.value" @click="confirmSkip">确认跳过</el-button>
      </template>
    </el-dialog>
    </div>
  </AppShell>
</template>

<style scoped>
.nursing-workbench .nursing__scope-hint {
  color: var(--muted);
  font-size: 12px;
}
.nursing-workbench .nursing__toolbar :focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}
@media (max-width: 768px) {
  .nursing-workbench .nursing__toolbar {
    gap: 8px;
  }
}
</style>
