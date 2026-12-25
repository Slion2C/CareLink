import type { EmrPatientBox, EmrTimelineItem } from '../../api/emr'

export type EmrBookPageKind = 'PROFILE' | 'RECORD'

export interface EmrBookPage {
  key: string
  kind: EmrBookPageKind
  index: number
  title: string
  recordId: string | null
  item: EmrTimelineItem | null
}

export function allergyStatusLabel(status: string | null | undefined): string {
  const value = (status ?? '').trim().toUpperCase()
  if (value === 'UNKNOWN') return '过敏史未核实'
  if (value === 'NONE_KNOWN') return '未记录已知过敏'
  if (value === 'HAS_ALLERGY') return '有过敏史'
  return '过敏史未获取'
}

export function emrCategoryLabel(category: string | null | undefined): string {
  if (category === 'INPATIENT') return '住院病历'
  if (category === 'OUTPATIENT') return '门诊病历'
  return '未知病历'
}

export function recordStatusLabel(status: string | null | undefined): string {
  switch (status) {
    case 'DRAFT':
      return '草稿'
    case 'PENDING_SIGN':
      return '待签名'
    case 'SIGNED':
      return '已签名'
    case 'ARCHIVED':
      return '已归档'
    case 'RETURNED_QC':
      return '质控退回'
    case 'VOID':
      return '已作废'
    default:
      return '未知状态'
  }
}

function timestamp(value: string | null | undefined): number {
  if (!value) return Number.NEGATIVE_INFINITY
  const parsed = Date.parse(value)
  return Number.isNaN(parsed) ? Number.NEGATIVE_INFINITY : parsed
}

export function sortEmrTimelineItems(items: EmrTimelineItem[]): EmrTimelineItem[] {
  return [...items].sort((left, right) => {
    const leftDate = (left.record.recordDate ?? '').trim()
    const rightDate = (right.record.recordDate ?? '').trim()
    if (leftDate !== rightDate) {
      if (!leftDate) return 1
      if (!rightDate) return -1
      const diff = timestamp(rightDate) - timestamp(leftDate)
      if (diff !== 0 && !Number.isNaN(diff)) return diff
      return rightDate.localeCompare(leftDate)
    }
    const leftCreated = left.record.createdAt ?? ''
    const rightCreated = right.record.createdAt ?? ''
    const diff = timestamp(rightCreated) - timestamp(leftCreated)
    if (diff !== 0 && !Number.isNaN(diff)) return diff
    return rightCreated.localeCompare(leftCreated)
  })
}

export function buildEmrBookPages(
  patient: EmrPatientBox | null | undefined,
  items: readonly EmrTimelineItem[],
): EmrBookPage[] {
  if (!patient) {
    return []
  }
  const sorted = sortEmrTimelineItems([...items])
  const pages: EmrBookPage[] = [{
    key: 'profile',
    kind: 'PROFILE',
    index: 0,
    title: '患者档案与过敏史',
    recordId: null,
    item: null,
  }]
  sorted.forEach((item, position) => {
    pages.push({
      key: `record:${item.record.recordId}`,
      kind: 'RECORD',
      index: position + 1,
      title: item.record.title || '未命名病历',
      recordId: item.record.recordId,
      item,
    })
  })
  return pages
}

export function clampEmrBookPage(index: number, total: number): number {
  if (!Number.isFinite(total) || total <= 0) {
    return 0
  }
  const maxIndex = Math.max(0, Math.floor(total) - 1)
  if (!Number.isFinite(index)) {
    return 0
  }
  const normalized = Math.trunc(index)
  if (normalized <= 0) {
    return 0
  }
  return Math.min(normalized, maxIndex)
}

export interface EmrRecordSeqScope {
  encounterId?: string | null
  registrationId?: string | null
  recordType?: string | null
  recordDate?: string | null
}

export interface EmrRecordSeqCandidate {
  encounterId?: string | null
  registrationId?: string | null
  recordType?: string | null
  recordDate?: string | null
  recordSeq?: number | null
}

/** 支持直接传病历记录（editor.store.records）或时间轴条目（timeline 的 { record }）。 */
export type EmrRecordSeqSource =
  | EmrRecordSeqCandidate
  | { record?: EmrRecordSeqCandidate | null }
  | null
  | undefined

function normalizeRecordSeq(value: number | null | undefined): number {
  const seq = Number(value)
  return Number.isFinite(seq) && seq > 0 ? Math.floor(seq) : 1
}

/**
 * 同日同类型病历的下一 recordSeq：
 * 扫描多个来源（timelineStation.timeline 与 editor.store.records 等）中同 encounterId（住院）
 * 或同 registrationId（门诊）、同 recordType、同 recordDate 的记录，取最大正整数 recordSeq
 * （缺省视为 1）并返回 max + 1；无匹配记录返回 1。
 * 后端缺省 recordSeq=1，同日同类型重复序号会触发唯一冲突，故新建时须自动递增。
 */
export function nextRecordSeqFor(
  scope: EmrRecordSeqScope,
  ...sources: ReadonlyArray<readonly EmrRecordSeqSource[] | null | undefined>
): number {
  const encounterId = String(scope.encounterId ?? '').trim()
  const registrationId = String(scope.registrationId ?? '').trim()
  const recordType = String(scope.recordType ?? '').trim()
  const recordDate = String(scope.recordDate ?? '').trim()
  if (!recordType || !recordDate) {
    return 1
  }
  let maxSeq = 0
  for (const source of sources) {
    if (!source) {
      continue
    }
    for (const entry of source) {
      if (!entry) {
        continue
      }
      const record: EmrRecordSeqCandidate = 'record' in entry
        ? (entry.record ?? {})
        : (entry as EmrRecordSeqCandidate)
      const sameScope = encounterId
        ? String(record.encounterId ?? '').trim() === encounterId
        : (registrationId ? String(record.registrationId ?? '').trim() === registrationId : false)
      if (!sameScope) {
        continue
      }
      if (String(record.recordType ?? '').trim() !== recordType) {
        continue
      }
      if (String(record.recordDate ?? '').trim() !== recordDate) {
        continue
      }
      const seq = normalizeRecordSeq(record.recordSeq)
      if (seq > maxSeq) {
        maxSeq = seq
      }
    }
  }
  return maxSeq > 0 ? maxSeq + 1 : 1
}

export function filterEmrPatientBoxes(
  patients: readonly EmrPatientBox[],
  keyword: string | null | undefined,
): EmrPatientBox[] {
  const normalized = (keyword ?? '').trim().toLowerCase()
  if (!normalized) {
    return [...patients]
  }
  return patients.filter((patient) => {
    const fields = [
      patient.patientName,
      patient.patientId,
      patient.inpatientNo,
      patient.admissionDiagnosisName,
    ]
    return fields.some((field) => (field ?? '').toLowerCase().includes(normalized))
  })
}
