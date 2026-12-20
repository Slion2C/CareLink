import { describe, it, expect, vi, beforeEach } from 'vitest'
import { useWorkbench } from '../composables/useWorkbench'
import * as encounterApi from '../api/encounters'
import * as admissionApi from '../api/admissions'
import * as bedApi from '../api/beds'

describe('useWorkbench KPI boundary', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  it('loads in-hospital, pre-admission, pending accept and empty-bed totals in parallel', async () => {
    const encounter = {
      encounterId: '9001',
      inpatientNo: 'IP202612200001',
      applicationId: '101',
      patientId: '10001',
      status: 'IN_HOSPITAL',
      admittingDepartmentId: '1001',
      admissionType: 'ELECTIVE',
      version: 2,
      createdAt: '2026-12-20T01:00:00Z',
    }
    vi.spyOn(encounterApi, 'fetchEncounters').mockImplementation(async (query) => {
      if (query?.status === 'IN_HOSPITAL') {
        return { items: [encounter], page: 1, size: 20, total: 4, pages: 1 }
      }
      return { items: [], page: 1, size: 20, total: 2, pages: 1 }
    })
    vi.spyOn(admissionApi, 'fetchApplications').mockResolvedValue({
      items: [],
      page: 1,
      size: 1,
      total: 3,
      pages: 3,
    })
    vi.spyOn(bedApi, 'fetchBedAvailability').mockResolvedValue({
      items: [],
      page: 1,
      size: 1,
      total: 8,
      pages: 8,
    })

    const workbench = useWorkbench()
    await workbench.loadOverview()

    expect(workbench.loading.value).toBe(false)
    expect(workbench.errorMessage.value).toBe('')
    expect(workbench.inHospitalCount.value).toBe(4)
    expect(workbench.preAdmissionCount.value).toBe(2)
    expect(workbench.pendingAcceptCount.value).toBe(3)
    expect(workbench.emptyBedCount.value).toBe(8)
    expect(workbench.encounters.value).toHaveLength(1)
    expect(workbench.encounters.value[0]?.inpatientNo).toBe('IP202612200001')
  })
})
