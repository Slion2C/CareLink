import { ref } from 'vue'
import { fetchEncounters, PATIENT_LIST_PAGE_SIZE } from '../api/encounters'
import { fetchEmrConflicts, fetchInpatientRecords, qcReturnEmr } from '../api/emr'
import { safeMessage, toErrorMessage } from './clinicalAsync'
import { emptyWriteKey, resetWriteKey, stableWriteKey, type WriteKeyBag } from '../utils/stableWriteKey'

export interface QcRow {
  encounterId: string
  inpatientNo: string
  patientName?: string | null
  patientId: string
  wardId: string
  recordId: string
  recordNo: string
  recordType: string
  title: string
  status: string
  unresolvedConflicts: number
  version: number
  qcRevisionNotice: boolean
  bedId?: string | null
  diagnosis?: string | null
  dueRule?: string | null
  dueAt?: string | null
  qcStatus?: string | null
  reviewStage?: string
  recordDate?: string
  qcReturnReason?: string | null
  signedAt?: string | null
  archivedAt?: string | null
}

export type QcGateStatus = 'READY_FOR_REVIEW' | 'REVIEW_REQUIRED' | 'BLOCKED'
export type QcDefectTone = 'danger' | 'warning'
export interface QcDefect {
  text: string
  tone: QcDefectTone
}
export type QcLevel = 'OK' | 'WARNING' | 'DEFECT'
export type QcDueState = 'ON_TIME' | 'WARNING' | 'OVERDUE'
export const QC_DUE_WARNING_HOURS = 6

export interface QcFilter {
  status: string
  keyword: string
  onlyConflicts: boolean
  level?: QcLevel | ''
  now?: Date | number | null
}

function resolveNow(now?: Date | number | null): number {
  if (now instanceof Date) {
    return now.getTime()
  }
  if (typeof now === 'number') {
    return now
  }
  return Date.now()
}

function dueTimestamp(row: QcRow): number | null {
  if (!row.dueAt) {
    return null
  }
  const parsed = Date.parse(row.dueAt)
  return Number.isFinite(parsed) ? parsed : null
}

export function qcGateStatus(row: QcRow): QcGateStatus {
  if (
    row.status === 'RETURNED_QC'
    || row.reviewStage === 'RETURNED_QC'
    || row.unresolvedConflicts > 0
  ) {
    return 'BLOCKED'
  }
  if (
    row.status === 'DRAFT'
    || row.status === 'PENDING_SIGN'
    || row.reviewStage === 'RESIDENT_DRAFT'
    || row.reviewStage === 'ATTENDING_REVIEW'
    || row.qcRevisionNotice
  ) {
    return 'REVIEW_REQUIRED'
  }
  return 'READY_FOR_REVIEW'
}

export function qcGateLabel(status: QcGateStatus): string {
  switch (status) {
    case 'READY_FOR_REVIEW':
      return '门控通过'
    case 'REVIEW_REQUIRED':
      return '需人工复核'
    default:
      return '阻断拦截'
  }
}

export function qcIsTerminal(row: QcRow): boolean {
  return row.status === 'ARCHIVED' || row.status === 'VOID'
}

export function qcDueState(row: QcRow, now?: Date | number | null): QcDueState {
  if (qcIsTerminal(row)) {
    return 'ON_TIME'
  }
  if (row.qcStatus === 'OVERDUE') {
    return 'OVERDUE'
  }
  const due = dueTimestamp(row)
  if (due !== null) {
    const diff = due - resolveNow(now)
    if (diff < 0) {
      return 'OVERDUE'
    }
    if (diff <= QC_DUE_WARNING_HOURS * 3600_000) {
      return 'WARNING'
    }
    return 'ON_TIME'
  }
  return row.qcStatus === 'WARNING' ? 'WARNING' : 'ON_TIME'
}

export function qcDueLabel(row: QcRow, now?: Date | number | null): string {
  if (row.status === 'ARCHIVED') {
    return '已归档'
  }
  if (row.status === 'VOID') {
    return '已作废'
  }
  const due = dueTimestamp(row)
  if (row.qcStatus === 'OVERDUE') {
    if (due !== null) {
      const diff = due - resolveNow(now)
      if (diff < 0) {
        return `已超时 ${Math.max(1, Math.ceil(-diff / 3600000))}h`
      }
    }
    return '已超时'
  }
  if (due !== null) {
    const diff = due - resolveNow(now)
    if (diff < 0) {
      return `已超时 ${Math.max(1, Math.ceil(-diff / 3600000))}h`
    }
    return `剩余 ${Math.ceil(diff / 3600000)}h`
  }
  return row.qcStatus === 'WARNING' ? '临期' : '未设时限'
}

export function qcDefects(row: QcRow, now?: Date | number | null): QcDefect[] {
  const defects: QcDefect[] = []
  const due = qcDueState(row, now)
  if (due === 'OVERDUE') {
    defects.push({ text: '书写超时', tone: 'danger' })
  }
  if (row.status === 'RETURNED_QC' || row.reviewStage === 'RETURNED_QC') {
    defects.push({ text: '质控已退回', tone: 'danger' })
  }
  if (row.unresolvedConflicts > 0) {
    defects.push({ text: `跨源冲突 ${row.unresolvedConflicts} 处`, tone: 'danger' })
  }
  if (qcGateStatus(row) === 'REVIEW_REQUIRED') {
    defects.push({ text: '证据待复核', tone: 'warning' })
  }
  if (due === 'WARNING') {
    defects.push({ text: '时效临期', tone: 'warning' })
  }
  return defects
}

export function qcLevelOf(row: QcRow, now?: Date | number | null): QcLevel {
  const defects = qcDefects(row, now)
  if (defects.some((defect) => defect.tone === 'danger')) {
    return 'DEFECT'
  }
  return defects.length > 0 ? 'WARNING' : 'OK'
}

export function qcLevelLabel(level: QcLevel): string {
  switch (level) {
    case 'OK':
      return '合规通过'
    case 'WARNING':
      return '临期/复核'
    default:
      return '缺陷/超时'
  }
}

export function qcGatingSummary(rows: readonly QcRow[], now?: Date | number | null): {
  total: number
  onTimeRate: number
  overdueOrReturned: number
  warning: number
  conflictOrBlocked: number
  ok: number
  warningOnly: number
  defect: number
} {
  let onTimeCount = 0
  let overdueOrReturned = 0
  let warning = 0
  let conflictOrBlocked = 0
  let ok = 0
  let warningOnly = 0
  let defect = 0
  for (const row of rows) {
    const due = qcDueState(row, now)
    const gate = qcGateStatus(row)
    if (due !== 'OVERDUE') {
      onTimeCount += 1
    }
    if (due === 'OVERDUE' || row.status === 'RETURNED_QC' || row.reviewStage === 'RETURNED_QC') {
      overdueOrReturned += 1
    }
    if (due === 'WARNING') {
      warning += 1
    }
    if (row.unresolvedConflicts > 0 || gate === 'BLOCKED') {
      conflictOrBlocked += 1
    }
    const level = qcLevelOf(row, now)
    if (level === 'OK') {
      ok += 1
    } else if (level === 'WARNING') {
      warningOnly += 1
    } else {
      defect += 1
    }
  }
  const total = rows.length
  return {
    total,
    onTimeRate: total === 0 ? 100 : Math.round((onTimeCount / total) * 100),
    overdueOrReturned,
    warning,
    conflictOrBlocked,
    ok,
    warningOnly,
    defect,
  }
}

function qcStatusWeight(row: QcRow, now?: Date | number | null): number {
  if (qcIsTerminal(row)) return 9
  if (row.status === 'RETURNED_QC' || row.reviewStage === 'RETURNED_QC') return 0
  if (row.status === 'SIGNED') return 6
  if (qcDueState(row, now) === 'OVERDUE') return 1
  if (row.unresolvedConflicts > 0) return 2
  if (row.status === 'PENDING_SIGN') return 3
  if (row.status === 'DRAFT') return 4
  return 5
}

/** 质控列表排序：状态权重（退回/超时在前、终态沉底）→ 截止时间升序（最逾期在前）。 */
export function sortQcRows(rows: readonly QcRow[], now?: Date | number | null): QcRow[] {
  return [...rows].sort((a, b) => {
    const weight = qcStatusWeight(a, now) - qcStatusWeight(b, now)
    if (weight !== 0) return weight
    const dueA = dueTimestamp(a)
    const dueB = dueTimestamp(b)
    if (dueA !== null && dueB !== null && dueA !== dueB) return dueA - dueB
    if (dueA !== null && dueB === null) return -1
    if (dueA === null && dueB !== null) return 1
    return (a.recordDate ?? '').localeCompare(b.recordDate ?? '')
  })
}

export function filterQcRows(rows: readonly QcRow[], query: QcFilter): QcRow[] {
  const keyword = query.keyword.trim().toLowerCase()
  return sortQcRows(rows.filter((row) => {
    if (query.status && row.status !== query.status) {
      return false
    }
    if (query.onlyConflicts && row.unresolvedConflicts <= 0) {
      return false
    }
    if (query.level && qcLevelOf(row, query.now) !== query.level) {
      return false
    }
    if (!keyword) {
      return true
    }
    return [row.patientName ?? '', row.inpatientNo, row.patientId, row.recordNo, row.title, row.recordType]
      .some((value) => value.toLowerCase().includes(keyword))
  }), query.now)
}

export function qcReturnBlockedReason(reason: string): string {
  return reason.trim() ? '' : '请填写退回原因'
}

export function qcMatchLabel(count: number): string {
  return `当前匹配 ${count} 条`
}

export function qcKpis(rows: readonly QcRow[]) {
  return {
    total: rows.length,
    pendingSign: rows.filter((row) => row.status === 'PENDING_SIGN').length,
    returned: rows.filter((row) => row.status === 'RETURNED_QC').length,
    unresolved: rows.reduce((sum, row) => sum + row.unresolvedConflicts, 0),
    archived: rows.filter((row) => row.status === 'ARCHIVED').length,
  }
}

export function useQualityControl() {
  const rows = ref<QcRow[]>([])
  const loading = ref(false)
  const errorMessage = ref('')
  const notice = ref('')
  const returnBag: WriteKeyBag = emptyWriteKey()

  async function reload(options?: { keepNotice?: boolean }) {
    loading.value = true
    errorMessage.value = ''
    if (!options?.keepNotice) {
      notice.value = ''
    }
    try {
      // 住院列表由后端按责任关系/病区授权/质控范围过滤（医生责任患者、护士病区级读、
      // 质控员与管理员全量）。前端不能再按登录科室筛病区：联调下医生科室（余组 201）
      // 与本地病区科室（1001）未对齐且 wardIds 未下发时，病区列表为空、质控恒无数据。
      const [inside, pendingDischarge] = await Promise.all([
        fetchEncounters({ status: 'IN_HOSPITAL', page: 1, size: PATIENT_LIST_PAGE_SIZE }),
        fetchEncounters({ status: 'PENDING_DISCHARGE', page: 1, size: PATIENT_LIST_PAGE_SIZE }),
      ])
      const encounters = [...new Map(
        [...inside.items, ...pendingDischarge.items].map((encounter) => [encounter.encounterId, encounter]),
      ).values()]
      const collected: QcRow[] = []
      for (const encounter of encounters) {
        const records = await fetchInpatientRecords(encounter.encounterId, 1, 50)
        for (const record of records.items) {
          const conflicts = await fetchEmrConflicts(record.recordId)
          collected.push({
            encounterId: encounter.encounterId,
            inpatientNo: encounter.inpatientNo,
            patientName: encounter.patientName ?? null,
            patientId: encounter.patientId,
            wardId: encounter.wardId ?? '',
            recordId: record.recordId,
            recordNo: record.recordNo,
            recordType: record.recordType,
            title: record.title,
            status: record.status,
            unresolvedConflicts: conflicts.filter((item) => !item.resolved).length,
            version: record.version,
            qcRevisionNotice: record.qcRevisionNotice,
            bedId: encounter.bedId ?? null,
            diagnosis: encounter.admissionDiagnosisName ?? null,
            dueRule: record.dueRule ?? null,
            dueAt: record.dueAt ?? null,
            qcStatus: record.qcStatus ?? null,
            reviewStage: record.reviewStage,
            recordDate: record.recordDate,
            qcReturnReason: record.qcReturnReason ?? null,
            signedAt: record.signedAt ?? null,
            archivedAt: record.archivedAt ?? null,
          })
        }
      }
      rows.value = collected
    } catch (error) {
      errorMessage.value = toErrorMessage(error, '质控列表加载失败')
      safeMessage('error', errorMessage.value)
    } finally {
      loading.value = false
    }
  }

  async function returnRecord(row: QcRow, reason: string) {
    const blocked = qcReturnBlockedReason(reason)
    if (blocked) {
      errorMessage.value = blocked
      safeMessage('warning', blocked)
      return null
    }
    const trimmed = reason.trim()
    const key = stableWriteKey(returnBag, { recordId: row.recordId, version: row.version, reason: trimmed })
    try {
      const updated = await qcReturnEmr(row.recordId, {
        reason: trimmed,
        version: row.version,
        expectedStatus: row.status,
      }, key)
      resetWriteKey(returnBag)
      errorMessage.value = ''
      await reload({ keepNotice: true })
      notice.value = updated.qcRevisionNotice
        ? '已质控退回。旧归档标记为 SUPERSEDED，对外透出 qcRevisionNotice。'
        : '已质控退回。旧归档将标记为 SUPERSEDED。'
      safeMessage('success', '已执行质控退回')
      return updated
    } catch (error) {
      errorMessage.value = toErrorMessage(error, '质控退回失败')
      safeMessage('error', errorMessage.value)
      return null
    }
  }

  return { rows, loading, errorMessage, notice, reload, returnRecord }
}
