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
  return category && category.trim() ? category : '未知病历'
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
    default:
      return status && status.trim() ? status : '未知'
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
