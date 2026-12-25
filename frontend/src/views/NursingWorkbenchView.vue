<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import dayjs from 'dayjs'
import { ElMessage } from 'element-plus'
import AppShell from '@/components/AppShell.vue'
import { fmtDateTime, labelOf } from '@/utils/labels'
import NurseWorkloadChart from '@/components/NurseWorkloadChart.vue'
import CareAssessmentPanel from '@/components/nursing/CareAssessmentPanel.vue'
import { useAuthStore } from '@/stores/auth'
import { useNursing, type ExecutionTask } from '@/composables/useNursing'
import { isSelfOnlyNursingScope, nursingActionVisibility, visibleWards, workloadRowKey } from '@/composables/useNursing'
import { useRolePermissions } from '@/composables/useRolePermissions'

const nursing = useNursing()
const auth = useAuthStore()
const { canAssignNursingTasks, canExecuteNursingTasks, canManageCareAssessment } = useRolePermissions()
const wardOptions = computed(() => visibleWards(nursing.wards.value, auth.wardIds))
const selfOnly = computed(() => isSelfOnlyNursingScope({
  canAssignNursingTasks: canAssignNursingTasks.value,
  canExecuteNursingTasks: canExecuteNursingTasks.value,
}))

watch(selfOnly, (value) => {
  if (value) {
    nursing.filters.nurseId = ''
  }
}, { immediate: true })

const assignOpen = ref(false)
const completeOpen = ref(false)
const skipOpen = ref(false)
const activeTask = ref<ExecutionTask | null>(null)
const nurseId = ref('')
const shiftCode = ref('DAY')
const comment = ref('')
const outcome = ref('COMPLETED')
const note = ref('')
const pdaChecked = ref(false)
const doubleCheckBy = ref('')
const skipReason = ref('')

function actions(task: ExecutionTask) {
  return nursingActionVisibility(
    {
      showClinicalNav: false,
      navAdmissions: false, navBeds: false, navOrders: false, navNursing: false,
      navEmr: false, navQc: false, navDischarge: false, navHandover: false,
      showConfig: false,
      canCreateAdmission: false,
      canAcceptAdmission: false,
      canCancelAdmission: false,
      canRecommendBed: false,
      canManageBed: false,
      canApproveOverflowBed: false,
      canAdmit: false,
      canTransferOrReissue: false,
      canRecommendDoctor: false,
      canAssignDoctor: false,
      canAcceptDoctor: false,
      canManageOrders: false,
      canVerifyOrders: false,
      canAssignNursingTasks: canAssignNursingTasks.value,
      canExecuteNursingTasks: canExecuteNursingTasks.value,
      canManageConsultations: false,
      canEditEmr: false,
      canSignInpatientEmr: false,
      canSignOutpatientEmr: false,
      canArchiveInpatientEmr: false,
      canArchiveOutpatientEmr: false,
      canUseAiAssistant: false,
      canQcReturnEmr: false,
      canInitiateDischarge: false,
      canManageCharges: false,
      canCompleteDischarge: false,
      canCancelDischarge: false,
      canAckCriticalValue: false,
      canAccessOutpatientStation: false,
      canCheckInOutpatientOrder: false,
      canReviewAllergy: false,
      canViewAllergy: false,
      canManageCareAssessment: false,
      canDoctorServiceRecommendation: false,
    },
    task.status,
  )
}

onMounted(async () => {
  try {
    await nursing.loadWards()
    const allowed = wardOptions.value
    if (auth.wardIds.length > 0 && allowed.length === 0) {
      ElMessage.error('当前账号没有授权病区')
      return
    }
    nursing.selectedWardId.value = allowed[0]?.wardId || ''
    if (!nursing.filters.date) {
      nursing.filters.date = dayjs().format('YYYY-MM-DD')
    }
    if (nursing.selectedWardId.value) {
      await nursing.reload()
    }
    window.addEventListener('ai-prefill', consumeAiPrefill)
  consumeAiPrefill()
  } catch {
    ElMessage.error(nursing.errorMessage.value || '护理工作台加载失败')
  }
})

async function changeWard(wardId: string) {
  nursing.selectedWardId.value = wardId
  try {
    await nursing.reload()
  } catch {
    ElMessage.error(nursing.errorMessage.value || '病区任务加载失败')
  }
}

async function applyFilter() {
  try {
    await nursing.reload()
  } catch {
    ElMessage.error(nursing.errorMessage.value || '筛选失败')
  }
}

const recommendLoading = ref(false)
const recommendCandidates = ref<Array<{ nurseId: string; nurseName?: string | null; taskPending: number; taskCompleted: number; workloadPoints: number; reasons: string[] }>>([])

async function loadRecommendation() {
  if (!nursing.selectedWardId.value) return
  recommendLoading.value = true
  try {
    const result = await nursing.loadAssignmentRecommendation(
      activeTask.value?.title || activeTask.value?.description || '',
      shiftCode.value,
    )
    recommendCandidates.value = result.candidates
    if (result.candidates.length > 0) {
      nurseId.value = result.candidates[0].nurseId
    }
  } catch {
    ElMessage.error('派工推荐加载失败')
  } finally {
    recommendLoading.value = false
  }
}

function openAssign(task: ExecutionTask) {
  activeTask.value = task
  nurseId.value = task.assignedNurseId || ''
  shiftCode.value = task.shiftCode || 'DAY'
  comment.value = ''
  recommendCandidates.value = []
  assignOpen.value = true
  void loadRecommendation()
}

/** AI 助手跳转预填：打开派工弹窗并填入推荐护士，等护士长确认。 */
function consumeAiPrefill() {
  const raw = sessionStorage.getItem('ai-pending-prefill')
  if (!raw) return
  try {
    const action = JSON.parse(raw)
    if (action?.payload?.form !== 'nurse-assign') return
    sessionStorage.removeItem('ai-pending-prefill')
    const task = nursing.tasks.value.find((item) => !item.assignedNurseId) || nursing.tasks.value[0]
    if (!task) {
      ElMessage.warning('暂无可派工任务，AI 推荐已保留在对话中')
      return
    }
    openAssign(task)
    nurseId.value = action.payload.nurseId || nurseId.value
    comment.value = action.payload.comment || ''
    ElMessage.success('已填入 AI 推荐排班，请确认后分派')
  } catch { /* 预填解析失败忽略 */ }
}

async function confirmAssign() {
  if (!activeTask.value || !nurseId.value.trim()) {
    ElMessage.warning('请填写责任护士')
    return
  }
  try {
    await nursing.assignTask(activeTask.value, {
      nurseId: nurseId.value.trim(),
      shiftCode: shiftCode.value,
      comment: comment.value.trim() || undefined,
    })
    assignOpen.value = false
    ElMessage.success('已分派')
  } catch {
    ElMessage.error(nursing.errorMessage.value || '分派失败')
  }
}

async function start(task: ExecutionTask) {
  try {
    await nursing.startTask(task)
    ElMessage.success('已开始执行')
  } catch {
    ElMessage.error(nursing.errorMessage.value || '开始失败')
  }
}

function openComplete(task: ExecutionTask) {
  activeTask.value = task
  outcome.value = 'COMPLETED'
  note.value = ''
  pdaChecked.value = false
  doubleCheckBy.value = ''
  completeOpen.value = true
}

async function confirmComplete() {
  if (!activeTask.value) {
    return
  }
  if ((outcome.value === 'DELAYED' || outcome.value === 'PATIENT_REFUSED') && !note.value.trim()) {
    ElMessage.warning('该状态必须填写说明')
    return
  }
  try {
    await nursing.completeTask(activeTask.value, {
      status: outcome.value,
      note: note.value.trim(),
      pdaChecked: pdaChecked.value,
      doubleCheckBy: doubleCheckBy.value,
    })
    completeOpen.value = false
    ElMessage.success('已登记执行结果')
  } catch {
    ElMessage.error(nursing.errorMessage.value || '登记失败')
  }
}

function openSkip(task: ExecutionTask) {
  activeTask.value = task
  skipReason.value = ''
  skipOpen.value = true
}

async function confirmSkip() {
  if (!activeTask.value || !skipReason.value.trim()) {
    ElMessage.warning('请填写跳过原因')
    return
  }
  try {
    await nursing.skipTask(activeTask.value, skipReason.value.trim())
    skipOpen.value = false
    ElMessage.success('已跳过任务，相关费用将自动退回')
  } catch {
    ElMessage.error(nursing.errorMessage.value || '跳过失败')
  }
}
</script>

<template>
  <AppShell title="护理任务与工作量">
    <div class="nursing__toolbar">
      <el-select
        :model-value="nursing.selectedWardId.value"
        placeholder="选择病区"
        style="width: 220px"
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
        @change="applyFilter"
      />
      <el-select v-model="nursing.filters.shiftCode" clearable placeholder="班次" style="width: 120px" @change="applyFilter">
        <el-option label="白班" value="DAY" />
        <el-option label="小夜" value="EVENING" />
        <el-option label="大夜" value="NIGHT" />
      </el-select>
      <el-select v-model="nursing.filters.status" clearable placeholder="状态" style="width: 140px" @change="applyFilter">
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
      <el-input
        v-if="!selfOnly"
        v-model="nursing.filters.nurseId"
        placeholder="责任护士 ID"
        style="width: 160px"
        @change="applyFilter"
      />
      <span v-if="selfOnly" class="nursing__scope-hint">仅显示本人任务与工作量</span>
    </div>
    <el-alert v-if="nursing.errorMessage.value" :title="nursing.errorMessage.value" type="error" show-icon />
    <CareAssessmentPanel
      v-if="canManageCareAssessment"
      :ward-id="nursing.selectedWardId.value"
      @tasks-created="applyFilter"
    />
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
    <el-table v-loading="nursing.loading.value" :data="nursing.tasks.value" row-key="taskId">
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

    <el-dialog v-model="assignOpen" title="分派护理任务" width="520px">
      <el-form label-width="96px">
        <el-form-item label="AI 推荐">
          <div v-loading="recommendLoading" class="assign-recommend">
            <p v-if="!recommendLoading && recommendCandidates.length === 0" class="assign-recommend__empty">暂无工作量数据，可手动填写护士 ID</p>
            <button
              v-for="(candidate, index) in recommendCandidates"
              :key="candidate.nurseId"
              type="button"
              class="assign-recommend__item"
              :class="{ 'is-active': nurseId === candidate.nurseId }"
              @click="nurseId = candidate.nurseId"
            >
              <strong>{{ index + 1 }}. {{ candidate.nurseName || '护士' }}（{{ candidate.nurseId }}）</strong>
              <span>待执行 {{ candidate.taskPending }} · 已完成 {{ candidate.taskCompleted }} · 点数 {{ candidate.workloadPoints }}</span>
              <span>{{ candidate.reasons.join('；') }}</span>
            </button>
          </div>
        </el-form-item>
        <el-form-item label="护士 ID">
          <el-input v-model="nurseId" />
        </el-form-item>
        <el-form-item label="班次">
          <el-select v-model="shiftCode">
            <el-option label="白班" value="DAY" />
            <el-option label="小夜" value="EVENING" />
            <el-option label="大夜" value="NIGHT" />
          </el-select>
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="comment" type="textarea" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="assignOpen = false">取消</el-button>
        <el-button type="primary" :loading="nursing.saving.value" @click="confirmAssign">确认分派</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="completeOpen" title="执行登记" width="480px">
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
          <el-input v-model="doubleCheckBy" placeholder="高危任务填写另一名护士 ID" />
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

    <el-dialog v-model="skipOpen" title="跳过任务" width="420px">
      <el-alert
        title="跳过后该任务已记账的费用将自动退回，可在费用明细中核对。"
        type="info"
        :closable="false"
        show-icon
        style="margin-bottom: 12px"
      />
      <el-input v-model="skipReason" type="textarea" maxlength="500" placeholder="跳过原因必填" />
      <template #footer>
        <el-button @click="skipOpen = false">取消</el-button>
        <el-button type="warning" :loading="nursing.saving.value" @click="confirmSkip">确认跳过</el-button>
      </template>
    </el-dialog>
  </AppShell>
</template>

<style scoped>
.nursing__toolbar {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 12px;
}

.nursing__stats {
  margin: 12px 0;
}

.nursing__scope-hint {
  align-self: center;
  color: var(--muted);
  font-size: 12px;
}
</style>

<style scoped>
.assign-recommend { display: grid; gap: 8px; width: 100%; min-height: 40px; }
.assign-recommend__empty { margin: 0; color: #64748b; font-size: 13px; }
.assign-recommend__item { display: grid; gap: 2px; text-align: left; padding: 10px 12px; border: 1px solid #dbe4ea; border-radius: 10px; background: #fff; cursor: pointer; }
.assign-recommend__item span { color: #64748b; font-size: 12px; }
.assign-recommend__item.is-active { border-color: #2e9e5b; background: #f0faf3; }
</style>
