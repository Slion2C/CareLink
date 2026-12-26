/**
 * 列表排序共享规则（与后端为准的排序保持一致，前端仅做同步复排/兜底）：
 * - 床号自然序：连续数字段按数值比较，2 床在 10 床前、501-2 在 501-10 前。
 * - 患者：有床位者在前按床号自然序；无床位者沉底，组内入院最久在前。
 * - 护理任务：逾期 → 待执行 → 执行中 → 已完成/终态沉底，组内计划时间升序。
 */

export function naturalCompare(left: string, right: string): number {
  let i = 0
  let j = 0
  while (i < left.length && j < right.length) {
    const a = left[i]
    const b = right[j]
    if (/\d/.test(a) && /\d/.test(b)) {
      let iEnd = i
      while (iEnd < left.length && /\d/.test(left[iEnd])) iEnd++
      let jEnd = j
      while (jEnd < right.length && /\d/.test(right[jEnd])) jEnd++
      const numA = left.slice(i, iEnd).replace(/^0+(?=\d)/, '')
      const numB = right.slice(j, jEnd).replace(/^0+(?=\d)/, '')
      if (numA.length !== numB.length) return numA.length - numB.length
      if (numA !== numB) return numA < numB ? -1 : 1
      i = iEnd
      j = jEnd
    } else {
      if (a !== b) return a < b ? -1 : 1
      i++
      j++
    }
  }
  const remaining = (left.length - i) - (right.length - j)
  if (remaining !== 0) return remaining
  return left < right ? -1 : left > right ? 1 : 0
}

export interface BedOrderedPatient {
  bedId?: string | null
  admissionTime?: string | null
  createdAt?: string | null
  encounterId: string
}

/**
 * 按床号自然序排序患者（bedCodeOf 返回床号，查不到返回 null/undefined）。
 * 仅当所有有 bedId 的患者都能解析出床号时才复排；床位目录不完整时
 * 原样返回后端顺序，避免把解析不到床号的患者误沉底。
 */
export function sortPatientsByBed<T extends BedOrderedPatient>(
  patients: readonly T[],
  bedCodeOf: (patient: T) => string | null | undefined,
): T[] {
  const codes = new Map<T, string | null>()
  for (const patient of patients) {
    const code = bedCodeOf(patient)?.trim() || null
    if (patient.bedId && !code) {
      return [...patients]
    }
    codes.set(patient, code)
  }
  return [...patients].sort((a, b) => {
    const codeA = codes.get(a) ?? null
    const codeB = codes.get(b) ?? null
    if (Boolean(codeA) !== Boolean(codeB)) return codeA ? -1 : 1
    if (codeA && codeB) {
      const byBed = naturalCompare(codeA, codeB)
      if (byBed !== 0) return byBed
    }
    const admissionA = a.admissionTime || ''
    const admissionB = b.admissionTime || ''
    if (Boolean(admissionA) !== Boolean(admissionB)) return admissionA ? -1 : 1
    if (admissionA !== admissionB) return admissionA < admissionB ? -1 : 1
    const createdA = a.createdAt || ''
    const createdB = b.createdAt || ''
    if (createdA !== createdB) return createdA < createdB ? -1 : 1
    return String(a.encounterId).localeCompare(String(b.encounterId))
  })
}

export interface NursingTaskLike {
  taskId: string
  status: string
  plannedAt?: string | null
}

const OPEN_TASK_STATUSES = new Set(['PENDING', 'ASSIGNED', 'DELAYED', 'IN_PROGRESS'])

/** 护理任务状态权重：逾期 0 → 待执行 1 → 执行中 2 → 已完成/终态 3（与后端一致）。 */
export function nursingTaskOrderWeight(
  task: Pick<NursingTaskLike, 'status' | 'plannedAt'>,
  nowMs: number = Date.now(),
): number {
  const status = String(task.status ?? '').trim().toUpperCase()
  if (OPEN_TASK_STATUSES.has(status) && task.plannedAt) {
    const planned = Date.parse(task.plannedAt)
    if (Number.isFinite(planned) && planned < nowMs) return 0
  }
  if (status === 'PENDING' || status === 'ASSIGNED' || status === 'DELAYED') return 1
  if (status === 'IN_PROGRESS') return 2
  return 3
}

/** 护理任务统一排序：状态权重升序 → 计划时间升序 → 编号升序（与后端一致）。 */
export function compareNursingTasks(
  a: NursingTaskLike,
  b: NursingTaskLike,
  nowMs: number = Date.now(),
): number {
  const byWeight = nursingTaskOrderWeight(a, nowMs) - nursingTaskOrderWeight(b, nowMs)
  if (byWeight !== 0) return byWeight
  const plannedA = a.plannedAt ? Date.parse(a.plannedAt) : Number.NaN
  const plannedB = b.plannedAt ? Date.parse(b.plannedAt) : Number.NaN
  const validA = Number.isFinite(plannedA)
  const validB = Number.isFinite(plannedB)
  if (validA !== validB) return validA ? -1 : 1
  if (validA && plannedA !== plannedB) return plannedA - plannedB
  return String(a.taskId).localeCompare(String(b.taskId))
}

export function sortNursingTasks<T extends NursingTaskLike>(
  tasks: readonly T[],
  nowMs: number = Date.now(),
): T[] {
  return [...tasks].sort((a, b) => compareNursingTasks(a, b, nowMs))
}
