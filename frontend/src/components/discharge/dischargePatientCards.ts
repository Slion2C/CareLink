import type { Encounter } from '@/api/encounters'

/**
 * 解析出院结算页当前应选中的患者：优先 route/传入的 encounterId（须存在于已加载 encounter 列表），
 * 匹配不到保留当前有效选择，再回退首个患者，避免无效 preset 导致空患者/白屏。
 */
export function resolveDischargeEncounterId(
  encounters: readonly Encounter[],
  preferredEncounterId?: unknown,
  currentEncounterId?: unknown,
): string {
  const preferred = typeof preferredEncounterId === 'string' ? preferredEncounterId.trim() : ''
  if (preferred && encounters.some((encounter) => encounter.encounterId === preferred)) {
    return preferred
  }
  const current = typeof currentEncounterId === 'string' ? currentEncounterId.trim() : ''
  if (current && encounters.some((encounter) => encounter.encounterId === current)) {
    return current
  }
  return encounters[0]?.encounterId ?? ''
}

export interface DischargePatientCardFilter {
  keyword?: string
  wardId?: string
  /** 住院状态筛选：IN_HOSPITAL 在院办理 / DISCHARGED 已出院只读查看结算。 */
  status?: string
}

export function filterDischargePatientCards(
  encounters: readonly Encounter[],
  criteria: DischargePatientCardFilter = {},
): Encounter[] {
  const keyword = String(criteria.keyword ?? '').trim().toLowerCase()
  const wardId = String(criteria.wardId ?? '').trim().toLowerCase()
  const status = String(criteria.status ?? '').trim()
  return encounters.filter((encounter) => {
    if (status && encounter.status !== status) {
      return false
    }
    if (wardId && String(encounter.wardId ?? '').trim().toLowerCase() !== wardId) {
      return false
    }
    if (!keyword) {
      return true
    }
    const values = [
      encounter.inpatientNo,
      encounter.patientId,
      encounter.admissionDiagnosisName,
      encounter.wardId,
      encounter.bedId,
      encounter.attendingDoctorId,
      encounter.residentDoctorId,
    ]
    return values.some((value) => String(value ?? '').toLowerCase().includes(keyword))
  })
}
