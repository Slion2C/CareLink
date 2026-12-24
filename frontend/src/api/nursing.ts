import { apiGet, apiPost } from './client'
import type { PageResult } from './paging'

export interface ExecutionTask {
  taskId: string
  planId?: string | null
  encounterId?: string | null
  wardId?: string | null
  taskType?: string | null
  title?: string | null
  description?: string | null
  assignedNurseId?: string | null
  assignedNurseName?: string | null
  shiftCode?: string | null
  plannedAt?: string | null
  status: string
  highRisk?: boolean | null
  doubleCheckBy?: string | null
  doubleCheckAt?: string | null
  points?: number | null
  startedAt?: string | null
  executedAt?: string | null
  executionNote?: string | null
  result?: Record<string, unknown> | null
  skipReason?: string | null
  version: number
}

export interface NursingTaskQuery {
  date?: string
  shiftCode?: string
  status?: string
  nurseId?: string
  page?: number
  size?: number
}

export interface TaskAssignRequest {
  nurseId: string
  shiftCode: string
  comment?: string
  version: number
}

export interface TaskCompleteRequest {
  status: string
  result?: Record<string, unknown>
  note?: string
  version: number
}

export interface NurseWorkload {
  wardId: string
  nurseId: string
  nurseName?: string | null
  statDate: string
  shiftCode: string
  taskTotal: number
  taskCompleted: number
  taskSkipped: number
  taskPending: number
  workloadPoints: number
  generatedAt?: string | null
}

export function fetchNursingTasks(wardId: string, query: NursingTaskQuery): Promise<PageResult<ExecutionTask>> {
  return apiGet<PageResult<ExecutionTask>>(`/wards/${wardId}/nursing-tasks`, { params: query })
}

export function assignNursingTask(taskId: string, body: TaskAssignRequest, idempotencyKey: string): Promise<ExecutionTask> {
  return apiPost<ExecutionTask>(`/nursing-tasks/${taskId}/assign`, body, idempotencyKey)
}

export function startNursingTask(taskId: string, version: number, idempotencyKey: string): Promise<ExecutionTask> {
  return apiPost<ExecutionTask>(`/nursing-tasks/${taskId}/start`, { version }, idempotencyKey)
}

export function completeNursingTask(taskId: string, body: TaskCompleteRequest, idempotencyKey: string): Promise<ExecutionTask> {
  return apiPost<ExecutionTask>(`/nursing-tasks/${taskId}/complete`, body, idempotencyKey)
}

export function skipNursingTask(taskId: string, reason: string, version: number, idempotencyKey: string): Promise<ExecutionTask> {
  return apiPost<ExecutionTask>(`/nursing-tasks/${taskId}/skip`, { reason, version }, idempotencyKey)
}

export function fetchWorkload(wardId: string, query: { date?: string; shiftCode?: string }): Promise<NurseWorkload[]> {
  return apiGet<NurseWorkload[]>(`/wards/${wardId}/workload`, { params: query })
}

export interface NurseAssignmentCandidate {
  nurseId: string
  nurseName?: string | null
  taskPending: number
  taskCompleted: number
  workloadPoints: number
  score: number
  reasons: string[]
}

export interface NurseAssignmentRecommendation {
  engine: string
  candidates: NurseAssignmentCandidate[]
}

export function fetchNurseAssignmentRecommendation(
  wardId: string,
  query: { date?: string; shiftCode?: string; taskDescription?: string },
): Promise<NurseAssignmentRecommendation> {
  return apiGet<NurseAssignmentRecommendation>(`/wards/${wardId}/nurse-assignment-recommendation`, { params: query })
}
