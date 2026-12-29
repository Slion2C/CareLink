import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import dayjs from 'dayjs'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '@/stores/auth'
import { consumePendingAiPrefill } from '@/stores/aiPrefill'
import {
  isSelfOnlyNursingScope,
  nursingActionVisibility,
  useNursing,
  visibleWards,
  workloadRowKey,
  type ExecutionTask,
} from '@/composables/useNursing'
import { useRolePermissions } from '@/composables/useRolePermissions'
import { NURSE_OPTIONS } from '@/utils/clinicalDictionaries'

export function useNursingWorkbench() {
  const nursing = useNursing()
  const auth = useAuthStore()
  const { canAssignNursingTasks, canExecuteNursingTasks, canManageCareAssessment } = useRolePermissions()
  const wardOptions = computed(() => visibleWards(nursing.wards.value, auth.wardIds, { roles: auth.roles, departmentId: auth.departmentId }))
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
  const recommendLoading = ref(false)
  const recommendCandidates = ref<Array<{
    nurseId: string
    nurseName?: string | null
    taskPending: number
    taskCompleted: number
    workloadPoints: number
    reasons: string[]
  }>>([])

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

  const nurseOptions = computed(() => {
    const map = new Map<string, string>()
    for (const row of nursing.workloads.value) {
      if (row.nurseId) map.set(String(row.nurseId), row.nurseName || '护士')
    }
    for (const task of nursing.tasks.value) {
      if (task.assignedNurseId) {
        map.set(String(task.assignedNurseId), task.assignedNurseName || map.get(String(task.assignedNurseId)) || '护士')
      }
    }
    for (const candidate of recommendCandidates.value) {
      map.set(String(candidate.nurseId), candidate.nurseName || map.get(String(candidate.nurseId)) || '护士')
    }
    for (const current of [nursing.filters.nurseId, nurseId.value, doubleCheckBy.value]) {
      if (current && !map.has(String(current))) map.set(String(current), '护士')
    }
    return [...map.entries()].map(([value, label]) => ({ value, label }))
  })
  const activeSelfNurseId = computed(() => String(activeTask.value?.assignedNurseId
    || (selfOnly.value ? (nursing.workloads.value[0]?.nurseId ?? nursing.tasks.value.find((task) => task.assignedNurseId)?.assignedNurseId ?? '') : '')).trim())
  const doubleCheckNurseOptions = computed(() => {
    const map = new Map<string, string>(NURSE_OPTIONS.map((item) => [String(item.value), item.label]))
    for (const item of nurseOptions.value) map.set(String(item.value), item.label)
    return [...map.entries()].filter(([value]) => value !== activeSelfNurseId.value).map(([value, label]) => ({ value, label }))
  })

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

  function consumeAiPrefill() {
    const action = consumePendingAiPrefill((item) => item.payload?.form === 'nurse-assign')
    if (!action) return
    const task = nursing.tasks.value.find((item) => !item.assignedNurseId) || nursing.tasks.value[0]
    if (!task) {
      ElMessage.warning('暂无可派工任务，AI 推荐已保留在对话中')
      return
    }
    openAssign(task)
    nurseId.value = action.payload.nurseId || nurseId.value
    comment.value = action.payload.comment || ''
    ElMessage.success('已填入 AI 推荐排班，请确认后分派')
  }

  async function confirmAssign() {
    if (!activeTask.value || !nurseId.value.trim()) {
      ElMessage.warning('请填写责任护士')
      return
    }
    if (activeTask.value.assignedNurseId
      && String(activeTask.value.assignedNurseId) !== nurseId.value.trim()
      && !comment.value.trim()) {
      ElMessage.warning('改派护理任务必须填写改派原因')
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
    if (activeTask.value.highRisk && (outcome.value === 'COMPLETED' || outcome.value === 'PARTIAL')
      && doubleCheckBy.value.trim() && activeSelfNurseId.value && doubleCheckBy.value.trim() === activeSelfNurseId.value) {
      ElMessage.warning('高危操作不能由执行护士本人核对')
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

  let prefillsHandler: (() => void) | null = null

  onMounted(async () => {
    try {
      await nursing.loadWards()
      const allowed = wardOptions.value
      if (allowed.length === 0) {
        // wardIds 空不默认全部病区（护士长除外）：无授权显式提示，不撞首病区
        ElMessage.error('当前账号没有授权病区：病区授权未下发且登录科室与本地病区科室不一致，请联系管理员确认病区授权')
        return
      }
      nursing.selectedWardId.value = allowed[0]?.wardId || ''
      if (!nursing.filters.date) {
        nursing.filters.date = dayjs().format('YYYY-MM-DD')
      }
      if (nursing.selectedWardId.value) {
        await nursing.reload()
      }
      if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
        prefillsHandler = () => consumeAiPrefill()
        window.addEventListener('ai-prefill', prefillsHandler)
        consumeAiPrefill()
      }
    } catch {
      ElMessage.error(nursing.errorMessage.value || '护理工作台加载失败')
    }
  })

  onBeforeUnmount(() => {
    if (prefillsHandler && typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
      window.removeEventListener('ai-prefill', prefillsHandler)
    }
    prefillsHandler = null
  })

  return {
    nursing,
    auth,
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
    nurseOptions,
    activeSelfNurseId,
    doubleCheckNurseOptions,
    actions,
    loadRecommendation,
    openAssign,
    consumeAiPrefill,
    confirmAssign,
    start,
    openComplete,
    confirmComplete,
    openSkip,
    confirmSkip,
    changeWard,
    applyFilter,
  }
}
