import { describe, it, expect, vi, beforeEach } from 'vitest'
import { useAdmissions } from '../composables/useAdmissions'
import { useBedBoard } from '../composables/useBedBoard'
import { useWorkbench } from '../composables/useWorkbench'
import { canCancelAdmissionStatus, rolePermissions } from '../composables/useRolePermissions'
import * as admissionApi from '../api/admissions'
import * as bedApi from '../api/beds'
import * as encounterApi from '../api/encounters'
import type { RoleCode } from '../types/api'

const emptyPage = { items: [], page: 1, size: 20, total: 0, pages: 0 }

describe('T2C review fixes', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  it('releases a bed with the live assignment id from B-05, not the bed id', async () => {
    vi.spyOn(encounterApi, 'fetchEncounterBedAssignments').mockResolvedValue([
      {
        assignmentId: 'asg-old',
        encounterId: '9001',
        bedId: '700',
        wardId: '501',
        roomId: '601',
        assignmentType: 'ADMISSION',
        status: 'RELEASED',
      },
      {
        assignmentId: 'asg-live',
        encounterId: '9001',
        bedId: '701',
        wardId: '501',
        roomId: '601',
        assignmentType: 'ADMISSION',
        status: 'ACTIVE',
      },
    ])
    const release = vi.spyOn(bedApi, 'releaseBed').mockResolvedValue({
      assignmentId: 'asg-live',
      encounterId: '9001',
      bedId: '701',
      wardId: '501',
      roomId: '601',
      assignmentType: 'ADMISSION',
      status: 'RELEASED',
    })
    vi.spyOn(bedApi, 'fetchWardBeds').mockResolvedValue([])
    vi.spyOn(encounterApi, 'fetchEncounters').mockResolvedValue(emptyPage)

    const board = useBedBoard()
    board.selectedWardId.value = '501'
    await board.releaseEncounterBed('9001', '离床', '701')

    expect(encounterApi.fetchEncounterBedAssignments).toHaveBeenCalledWith('9001')
    expect(release).toHaveBeenCalledWith('asg-live', { reason: '离床' }, expect.any(String))
    expect(release.mock.calls.some((call) => call[0] === '701')).toBe(false)
    expect(bedApi.fetchWardBeds).toHaveBeenCalledWith('501')
    expect(encounterApi.fetchEncounters).toHaveBeenCalled()
  })

  it('sends the doctor recommendation contract and forwards recommendationId on assign', async () => {
    const recommend = vi.spyOn(encounterApi, 'recommendDoctors').mockResolvedValue({
      recommendationId: 'rec-1',
      encounterId: '9001',
      candidates: [
        {
          rank: 1,
          doctorId: '3003',
          doctorName: '主治医生丙',
          departmentId: '1001',
          specialtyMatch: ['CARD'],
          activePatientCount: 4,
          score: 90,
          reasons: ['专科匹配'],
        },
      ],
    })
    const assign = vi.spyOn(encounterApi, 'assignDoctor').mockResolvedValue({
      assignmentId: 'das-1',
      encounterId: '9001',
      doctorId: '3003',
      doctorName: '主治医生丙',
      role: 'ATTENDING',
      status: 'ACTIVE',
      version: 1,
    })
    vi.spyOn(encounterApi, 'fetchTimeline').mockResolvedValue(emptyPage)
    vi.spyOn(encounterApi, 'fetchDoctorAssignments').mockResolvedValue([])

    const workbench = useWorkbench()
    workbench.detail.value = {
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
    await workbench.recommendDoctor('9001', { specialtyCode: 'CARD', includeWorkload: true })
    expect(recommend).toHaveBeenCalledWith(
      '9001',
      { departmentId: '1001', specialtyCode: 'CARD', includeWorkload: true },
      expect.any(String),
    )

    await workbench.assignDoctor('9001', {
      doctorId: '3003',
      role: 'ATTENDING',
      recommendationId: 'rec-1',
    })
    expect(assign).toHaveBeenCalledWith(
      '9001',
      { doctorId: '3003', role: 'ATTENDING', recommendationId: 'rec-1' },
      expect.any(String),
    )
    expect(workbench.recommendation.value).toBeNull()
    expect(encounterApi.fetchDoctorAssignments).toHaveBeenCalledWith('9001')
    expect(encounterApi.fetchTimeline).toHaveBeenCalled()
  })

  it('keeps the admission list filter after creating a draft', async () => {
    const query = { status: 'SUBMITTED', keyword: '胸痛', page: 1, size: 20 }
    const fetch = vi.spyOn(admissionApi, 'fetchApplications').mockResolvedValue(emptyPage)
    vi.spyOn(admissionApi, 'createApplication').mockResolvedValue({
      applicationId: '101',
      applyNo: 'ZYSQ1',
      patientId: '10001',
      sourceType: 'OUTPATIENT',
      applicantDoctorId: '3001',
      applicantDepartmentId: '1001',
      targetDepartmentId: '1001',
      admissionReason: '胸痛',
      priority: 'NORMAL',
      isolationRequired: false,
      status: 'DRAFT',
      createdAt: '2026-12-20T01:00:00Z',
      updatedAt: '2026-12-20T01:00:00Z',
      version: 0,
    })

    const admissions = useAdmissions()
    await admissions.loadApplications(query)
    await admissions.createDraft({
      patientId: '10001',
      sourceType: 'OUTPATIENT',
      targetDepartmentId: '1001',
      applicantDepartmentId: '1001',
      admissionReason: '胸痛',
    })

    expect(fetch).toHaveBeenLastCalledWith(query)
  })

  it('maps the seven roles onto clinical write permissions', () => {
    const flags = (role: RoleCode) => rolePermissions([role])
    const admin = flags('ADMIN')
    expect(admin.showClinicalNav).toBe(false)
    expect(admin.showConfig).toBe(true)
    expect(admin.canCreateAdmission).toBe(false)
    expect(admin.canAcceptAdmission).toBe(false)
    expect(admin.canManageBed).toBe(false)
    expect(admin.canAdmit).toBe(false)
    expect(admin.canRecommendBed).toBe(false)
    expect(admin.canRecommendDoctor).toBe(false)
    expect(admin.canAssignDoctor).toBe(false)

    const head = flags('HEAD_NURSE')
    expect(head.showClinicalNav).toBe(true)
    expect(head.canAcceptAdmission).toBe(true)
    expect(head.canManageBed).toBe(true)
    expect(head.canAdmit).toBe(true)
    expect(head.canTransferOrReissue).toBe(true)
    expect(head.canCreateAdmission).toBe(false)

    const qc = flags('QC_OFFICER')
    expect(qc.showClinicalNav).toBe(true)
    expect(qc.canRecommendBed).toBe(false)
    expect(qc.canRecommendDoctor).toBe(false)
    expect(qc.canManageBed).toBe(false)

    expect(flags('RESIDENT').canCreateAdmission).toBe(true)
    expect(flags('RESIDENT').canAcceptDoctor).toBe(true)
    expect(flags('RESIDENT').canAssignDoctor).toBe(false)
    expect(flags('NURSE').canAdmit).toBe(true)
    expect(flags('NURSE').canManageBed).toBe(false)
    expect(flags('CHIEF').canApproveOverflowBed).toBe(true)
    expect(flags('ATTENDING').canAssignDoctor).toBe(true)
    expect(flags('ATTENDING').canAcceptAdmission).toBe(false)
    expect(canCancelAdmissionStatus('WAIT_BED')).toBe(true)
    expect(canCancelAdmissionStatus('ADMITTED')).toBe(false)
    expect(canCancelAdmissionStatus('DISCHARGED')).toBe(false)
  })
})
