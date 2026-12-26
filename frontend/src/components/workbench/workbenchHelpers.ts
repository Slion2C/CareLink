import type { BedResource, Ward } from '@/api/config'
import type { Encounter } from '@/api/encounters'
import type { RoleCode } from '@/types/api'
import { sortPatientsByBed } from '@/utils/listOrdering'
import { labelOf } from '@/utils/labels'

export interface BedDisplayInfo {
  bedLabel: string
  wardLabel: string
  isFallbackId: boolean
  rawBedId: string | null
}

export interface BedOccupancySummary {
  occupied: number
  available: number
  reserved: number
  unavailable: number
  total: number
  occupancyRate: number
}

export interface DiagnosisSummaryItem {
  name: string
  count: number
  percent: number
}

export interface EncounterFilterCriteria {
  status: 'ALL' | 'IN_HOSPITAL' | 'PRE_ADMISSION'
  keyword: string
}

const ROLE_LABELS: Record<RoleCode, string> = {
  RESIDENT: '住院医师',
  ATTENDING: '主治医师',
  CHIEF: '主任医师',
  DOCTOR: '医生',
  EXAM_DOCTOR: '检查医生',
  PHARMACIST: '药师',
  NURSE: '护士',
  HEAD_NURSE: '护士长',
  QC_OFFICER: '质控员',
  ADMIN: '管理员',
}

const ADMISSION_TYPE_LABELS: Record<string, string> = {
  ELECTIVE: '择期',
  EMERGENCY: '急诊',
  TRANSFER: '转入',
  REFERRAL: '转诊',
}

export function formatRoleLabels(roles: readonly RoleCode[]): string[] {
  if (!roles || roles.length === 0) {
    return []
  }
  return roles.map((role) => ROLE_LABELS[role] ?? role).filter((label) => Boolean(label))
}

export function formatEncounterStatus(status: string): { label: string; tone: 'success' | 'warning' | 'info' | 'neutral' } {
  switch ((status ?? '').trim().toUpperCase()) {
    case 'IN_HOSPITAL':
      return { label: '在院', tone: 'success' }
    case 'PRE_ADMISSION':
      return { label: '预住院', tone: 'warning' }
    case 'PENDING_ACCEPT':
      return { label: '待接收', tone: 'info' }
    case 'DISCHARGED':
      return { label: '已出院', tone: 'neutral' }
    case 'PENDING_DISCHARGE':
      return { label: '待出院', tone: 'warning' }
    default:
      return { label: status ? labelOf(status) : '未知', tone: 'neutral' }
  }
}

export function formatAdmissionType(type: string | null | undefined): string {
  if (!type || !type.trim()) {
    return ''
  }
  return ADMISSION_TYPE_LABELS[type.trim().toUpperCase()] ?? ''
}

export function formatBedDisplay(
  bedId: string | null | undefined,
  wardId: string | null | undefined,
  bedMap: Map<string, BedResource>,
  wardMap: Map<string, Ward>,
): BedDisplayInfo {
  const rawBedId = bedId == null ? null : String(bedId).trim()
  const cleanWardId = wardId == null ? '' : String(wardId).trim()
  const ward = cleanWardId ? wardMap.get(cleanWardId) : undefined
  const wardName = ward?.wardName ?? ''
  if (!rawBedId) {
    return {
      bedLabel: '未分床',
      wardLabel: wardName,
      isFallbackId: false,
      rawBedId: null,
    }
  }
  const bed = bedMap.get(rawBedId)
  if (bed) {
    const bedWard = (bed.wardId ? wardMap.get(String(bed.wardId)) : undefined) ?? ward
    return {
      bedLabel: bed.bedCode,
      wardLabel: bedWard?.wardName ?? wardName,
      isFallbackId: false,
      rawBedId,
    }
  }
  const bedLabel = rawBedId.length > 8 ? `床位 …${rawBedId.slice(-4)}` : rawBedId
  return {
    bedLabel,
    wardLabel: wardName,
    isFallbackId: true,
    rawBedId,
  }
}

export function filterEncounters(
  encounters: readonly Encounter[],
  criteria: EncounterFilterCriteria,
  bedMap: Map<string, BedResource>,
  wardMap: Map<string, Ward>,
): Encounter[] {
  const keyword = (criteria.keyword ?? '').trim().toLowerCase()
  const filtered = encounters.filter((encounter) => {
    if (criteria.status !== 'ALL' && encounter.status !== criteria.status) {
      return false
    }
    if (!keyword) {
      return true
    }
    const bed = formatBedDisplay(encounter.bedId, encounter.wardId, bedMap, wardMap)
    return [
      encounter.inpatientNo,
      encounter.patientId,
      encounter.admissionDiagnosisName ?? '',
      bed.bedLabel,
      bed.wardLabel,
    ].some((field) => String(field ?? '').toLowerCase().includes(keyword))
  })
  // 与后端一致的床位序（床号自然序、无床沉底）；床位目录不完整时保持后端顺序。
  return sortPatientsByBed(filtered, (encounter) =>
    encounter.bedId ? bedMap.get(String(encounter.bedId))?.bedCode : null)
}

export function computeBedSummary(
  inHospital: number,
  emptyBeds: number,
  wardBeds?: readonly BedResource[] | null,
): BedOccupancySummary {
  if (wardBeds && wardBeds.length > 0) {
    let occupied = 0
    let available = 0
    let reserved = 0
    let unavailable = 0
    for (const bed of wardBeds) {
      const status = (bed?.status ?? '').trim().toUpperCase()
      if (status === 'OCCUPIED') {
        occupied += 1
      } else if (status === 'AVAILABLE') {
        available += 1
      } else if (status === 'RESERVED') {
        reserved += 1
      } else {
        unavailable += 1
      }
    }
    const total = wardBeds.length
    return {
      occupied,
      available,
      reserved,
      unavailable,
      total,
      occupancyRate: total > 0 ? Math.round((occupied / total) * 100) : 0,
    }
  }
  const occupied = Math.max(0, Number(inHospital) || 0)
  const available = Math.max(0, Number(emptyBeds) || 0)
  const total = occupied + available
  return {
    occupied,
    available,
    reserved: 0,
    unavailable: 0,
    total,
    occupancyRate: total > 0 ? Math.round((occupied / total) * 100) : 0,
  }
}

export function summarizeDiagnoses(encounters: readonly Encounter[], limit = 6): DiagnosisSummaryItem[] {
  if (!encounters || encounters.length === 0) {
    return []
  }
  const counts = new Map<string, number>()
  for (const encounter of encounters) {
    const name = encounter.admissionDiagnosisName?.trim() || '未填写诊断'
    counts.set(name, (counts.get(name) ?? 0) + 1)
  }
  const ordered = [...counts.entries()]
    .sort((left, right) => right[1] - left[1] || left[0].localeCompare(right[0], 'zh-CN'))
    .slice(0, Math.max(0, limit))
  return ordered.map(([name, count]) => ({
    name,
    count,
    percent: Math.round((count / encounters.length) * 100),
  }))
}
