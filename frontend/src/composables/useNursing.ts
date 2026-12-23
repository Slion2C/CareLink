import { reactive, ref } from 'vue'
import dayjs from 'dayjs'
import { ApiError } from '../api/client'
import * as configApi from '../api/config'
import * as nursingApi from '../api/nursing'
import type { Ward } from '../api/config'
import type { ExecutionTask, NurseWorkload, TaskAssignRequest } from '../api/nursing'
import type { RolePermissionFlags } from './useRolePermissions'
import { emptyWriteKey, resetWriteKey, stableWriteKey, type WriteKeyBag } from '../utils/stableWriteKey'

const ASSIGNABLE = ['PENDING', 'ASSIGNED', 'DELAYED']
const STARTABLE = ['PENDING', 'ASSIGNED', 'DELAYED']
const OPENABLE = ['PENDING', 'ASSIGNED', 'IN_PROGRESS', 'DELAYED']

export type { ExecutionTask, NurseWorkload, Ward }

export interface CompleteInput {
  status: string
  note: string
  pdaChecked: boolean
  doubleCheckBy: string
}

export function visibleWards<T extends { wardId: string; wardCode: string }>(
  wards: readonly T[],
  wardIds: readonly string[],
): T[] {
  if (wardIds.length === 0) {
    return [...wards]
  }
  const allowed = new Set(wardIds)
  return wards.filter((ward) => allowed.has(ward.wardId) || allowed.has(ward.wardCode))
}

export function workloadRowKey(row: { nurseId?: string | null; shiftCode?: string | null }): string {
  return `${row.nurseId ?? ''}-${row.shiftCode ?? ''}`
}

export function isSelfOnlyNursingScope(
  flags: Partial<Pick<RolePermissionFlags, 'canAssignNursingTasks' | 'canExecuteNursingTasks'>>,
): boolean {
  return Boolean(flags.canExecuteNursingTasks) && !flags.canAssignNursingTasks
}

export function buildExecutionResult(pdaChecked: boolean, doubleCheckBy: string): Record<string, unknown> {
  const result: Record<string, unknown> = { pdaChecked }
  const checker = doubleCheckBy.trim()
  if (checker) {
    result.doubleCheckBy = checker
  }
  return result
}

export function nursingActionVisibility(flags: RolePermissionFlags, status: string) {
  return {
    canAssign: flags.canAssignNursingTasks && ASSIGNABLE.includes(status),
    canStart: flags.canExecuteNursingTasks && STARTABLE.includes(status),
    canComplete: flags.canExecuteNursingTasks && OPENABLE.includes(status),
    canSkip: flags.canExecuteNursingTasks && OPENABLE.includes(status),
  }
}

export function nursingShiftLabel(shiftCode: string | null | undefined): string {
  if (shiftCode === 'DAY') return '白班'
  if (shiftCode === 'EVENING') return '小夜班'
  if (shiftCode === 'NIGHT') return '大夜班'
  return shiftCode && shiftCode.trim() ? shiftCode : '未分班'
}

export function workloadChartOption(rows: NurseWorkload[]) {
  const labels = rows.map((row) => `${row.nurseName || row.nurseId} · ${nursingShiftLabel(row.shiftCode)}`)
  const barBase = {
    type: 'bar' as const,
    barMaxWidth: 28,
    barGap: '20%',
    barCategoryGap: '35%',
  }
  return {
    tooltip: { trigger: 'axis' as const },
    legend: { data: ['已完成', '待执行', '已跳过', '工作量点数'], top: 0 },
    grid: { left: 48, right: 48, bottom: 44, top: 44 },
    xAxis: { type: 'category' as const, data: labels, axisLabel: { interval: 0 } },
    yAxis: [
      { type: 'value' as const, name: '任务数' },
      { type: 'value' as const, name: '点数' },
    ],
    series: [
      { ...barBase, name: '已完成', data: rows.map((row) => row.taskCompleted) },
      { ...barBase, name: '待执行', data: rows.map((row) => row.taskPending) },
      { ...barBase, name: '已跳过', data: rows.map((row) => row.taskSkipped) },
      {
        name: '工作量点数',
        type: 'line' as const,
        yAxisIndex: 1,
        symbolSize: 7,
        data: rows.map((row) => Number(row.workloadPoints)),
      },
    ],
  }
}

function messageOf(error: unknown): string {
  if (error instanceof ApiError) {
    return error.message
  }
  return error instanceof Error ? error.message : '请求失败'
}

export function useNursing() {
  const wards = ref<Ward[]>([])
  const selectedWardId = ref('')
  const tasks = ref<ExecutionTask[]>([])
  const workloads = ref<NurseWorkload[]>([])
  const filters = reactive({
    date: dayjs().format('YYYY-MM-DD'),
    shiftCode: '',
    status: '',
    nurseId: '',
  })
  const loading = ref(false)
  const saving = ref(false)
  const errorMessage = ref('')
  const lastErrorCode = ref<number | null>(null)
  const assignBag: WriteKeyBag = emptyWriteKey()
  const startBag: WriteKeyBag = emptyWriteKey()
  const completeBag: WriteKeyBag = emptyWriteKey()
  const skipBag: WriteKeyBag = emptyWriteKey()

  function remember(error: unknown) {
    lastErrorCode.value = error instanceof ApiError ? error.code : null
    errorMessage.value = messageOf(error)
  }

  function taskQuery() {
    return {
      date: filters.date || undefined,
      shiftCode: filters.shiftCode || undefined,
      status: filters.status || undefined,
      nurseId: filters.nurseId || undefined,
      page: 1,
      size: 50,
    }
  }

  async function loadWards() {
    loading.value = true
    errorMessage.value = ''
    lastErrorCode.value = null
    try {
      wards.value = await configApi.fetchWards()
    } catch (error) {
      wards.value = []
      remember(error)
      throw error
    } finally {
      loading.value = false
    }
  }

  async function reload() {
    const wardId = selectedWardId.value
    if (!wardId) {
      tasks.value = []
      workloads.value = []
      return
    }
    loading.value = true
    errorMessage.value = ''
    lastErrorCode.value = null
    try {
      const [queue, stats] = await Promise.all([
        nursingApi.fetchNursingTasks(wardId, taskQuery()),
        nursingApi.fetchWorkload(wardId, {
          date: filters.date || undefined,
          shiftCode: filters.shiftCode || undefined,
        }),
      ])
      tasks.value = queue.items
      workloads.value = stats
    } catch (error) {
      tasks.value = []
      workloads.value = []
      remember(error)
      throw error
    } finally {
      loading.value = false
    }
  }

  async function assignTask(task: ExecutionTask, body: Omit<TaskAssignRequest, 'version'>) {
    const payload = { ...body, version: task.version }
    const key = stableWriteKey(assignBag, { taskId: task.taskId, ...payload })
    return mutate(assignBag, () => nursingApi.assignNursingTask(task.taskId, payload, key))
  }

  async function startTask(task: ExecutionTask) {
    const payload = { taskId: task.taskId, version: task.version, action: 'start' }
    const key = stableWriteKey(startBag, payload)
    return mutate(startBag, () => nursingApi.startNursingTask(task.taskId, task.version, key))
  }

  async function completeTask(task: ExecutionTask, input: CompleteInput) {
    const result = buildExecutionResult(input.pdaChecked, input.doubleCheckBy)
    const body = {
      status: input.status,
      note: input.note,
      result,
      version: task.version,
    }
    const key = stableWriteKey(completeBag, { taskId: task.taskId, ...body })
    return mutate(completeBag, () => nursingApi.completeNursingTask(task.taskId, body, key))
  }

  async function skipTask(task: ExecutionTask, reason: string) {
    const payload = { taskId: task.taskId, reason, version: task.version }
    const key = stableWriteKey(skipBag, payload)
    return mutate(skipBag, () => nursingApi.skipNursingTask(task.taskId, reason, task.version, key))
  }

  async function mutate(bag: WriteKeyBag, action: () => Promise<ExecutionTask>) {
    saving.value = true
    errorMessage.value = ''
    lastErrorCode.value = null
    try {
      const saved = await action()
      resetWriteKey(bag)
      await reload()
      return saved
    } catch (error) {
      remember(error)
      throw error
    } finally {
      saving.value = false
    }
  }

  async function loadAssignmentRecommendation(taskDescription: string, shiftCode: string) {
    return nursingApi.fetchNurseAssignmentRecommendation(selectedWardId.value, {
      date: filters.date || undefined,
      shiftCode,
      taskDescription,
    })
  }

  return {
    loadAssignmentRecommendation,
    wards,
    selectedWardId,
    tasks,
    workloads,
    filters,
    loading,
    saving,
    errorMessage,
    lastErrorCode,
    loadWards,
    reload,
    assignTask,
    startTask,
    completeTask,
    skipTask,
  }
}
