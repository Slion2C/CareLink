import type { Encounter } from '@/api/encounters'

export interface PatientCardFilter {
  keyword?: string
  wardId?: string
}

const KEYWORD_FIELDS: readonly (keyof Encounter)[] = [
  'inpatientNo',
  'patientId',
  'admissionDiagnosisName',
  'wardId',
  'bedId',
  'attendingDoctorId',
  'residentDoctorId',
]

export function filterOrderPatientCards(
  encounters: readonly Encounter[],
  criteria: PatientCardFilter,
): Encounter[] {
  const keyword = (criteria.keyword ?? '').trim().toLowerCase()
  const wardId = (criteria.wardId ?? '').trim().toLowerCase()
  return encounters.filter((encounter) => {
    if (wardId) {
      const encounterWard = String(encounter.wardId ?? '').trim().toLowerCase()
      if (!encounterWard || encounterWard !== wardId) {
        return false
      }
    }
    if (!keyword) {
      return true
    }
    return KEYWORD_FIELDS.some((field) => {
      const value = encounter[field]
      return String(value ?? '').toLowerCase().includes(keyword)
    })
  })
}

export interface CreateOpenCoordinatorOptions {
  getSelectedEncounterId: () => string
  setSelectedEncounterId: (encounterId: string) => void
  getOpeningEncounterId: () => string | null
  setOpeningEncounterId: (encounterId: string | null) => void
  loadOrders: () => Promise<void>
  getErrorMessage: () => string
  onError: (message: string) => void
  resetCreateForm: () => void
  clearPreviewPlans: () => void
  openCreateDialog: () => void
}

export interface CreateOpenCoordinator {
  invalidatePending: () => void
  openCreateFor: (encounterId: string) => Promise<boolean>
}

export function createOrderCreateCoordinator(
  options: CreateOpenCoordinatorOptions,
): CreateOpenCoordinator {
  let requestSeq = 0

  function isCurrent(seq: number, encounterId: string): boolean {
    return seq === requestSeq && options.getSelectedEncounterId() === encounterId
  }

  function invalidatePending() {
    requestSeq += 1
    if (options.getOpeningEncounterId() !== null) {
      options.setOpeningEncounterId(null)
    }
  }

  async function openCreateFor(encounterId: string): Promise<boolean> {
    const id = String(encounterId ?? '').trim()
    if (!id) {
      return false
    }
    if (options.getOpeningEncounterId() === id) {
      return false
    }
    const seq = ++requestSeq
    options.setSelectedEncounterId(id)
    options.setOpeningEncounterId(id)
    try {
      try {
        await options.loadOrders()
      } catch {
        if (!isCurrent(seq, id)) {
          return false
        }
        options.onError(options.getErrorMessage() || '医嘱列表加载失败')
      }
      if (!isCurrent(seq, id)) {
        return false
      }
      options.resetCreateForm()
      options.clearPreviewPlans()
      options.openCreateDialog()
      return true
    } finally {
      if (seq === requestSeq) {
        options.setOpeningEncounterId(null)
      }
    }
  }

  return { invalidatePending, openCreateFor }
}
