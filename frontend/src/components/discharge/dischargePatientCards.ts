import type { Encounter } from '@/api/encounters'

export interface DischargePatientCardFilter {
  keyword?: string
  wardId?: string
}

export function filterDischargePatientCards(
  encounters: readonly Encounter[],
  criteria: DischargePatientCardFilter = {},
): Encounter[] {
  const keyword = String(criteria.keyword ?? '').trim().toLowerCase()
  const wardId = String(criteria.wardId ?? '').trim().toLowerCase()
  return encounters.filter((encounter) => {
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
