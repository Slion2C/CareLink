import { describe, it, expect, vi, beforeEach } from 'vitest'
import { useAdmissions } from '../composables/useAdmissions'
import { useBedBoard } from '../composables/useBedBoard'
import * as admissionApi from '../api/admissions'
import * as bedApi from '../api/beds'
import * as configApi from '../api/config'
import { ApiError } from '../api/client'

/**
 * AGY T2C 前端住院申请与床位看板 Composable 契约红灯测试（严禁 Grok 删改断言）：
 * 验证 View -> composable -> api 单向分层调用链、列表加载及 50006 抢床冲突错误透出。
 */
describe('Wave 2 Admissions & BedBoard Composables Contract', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  it('useAdmissions loads paginated applications via api/admissions', async () => {
    vi.spyOn(admissionApi, 'fetchApplications').mockResolvedValue({
      items: [
        {
          applicationId: '101',
          applyNo: 'ZYSQ202612200001',
          patientId: '10001',
          sourceType: 'OUTPATIENT',
          applicantDoctorId: '3001',
          applicantDepartmentId: '1001',
          targetDepartmentId: '1001',
          admissionReason: '胸痛待查',
          priority: 'URGENT',
          isolationRequired: false,
          status: 'SUBMITTED',
          createdAt: '2026-12-20T01:00:00Z',
          updatedAt: '2026-12-20T01:00:00Z',
          version: 1,
        },
      ],
      page: 1,
      size: 20,
      total: 1,
      pages: 1,
    })

    const state = useAdmissions()
    await state.loadApplications()

    expect(state.loading.value).toBe(false)
    expect(state.errorMessage.value).toBe('')
    expect(state.applications.value).toHaveLength(1)
    expect(state.total.value).toBe(1)
  })

  it('useBedBoard loads ward beds and surfaces 50006 BED_CONFLICT error on assign failure', async () => {
    vi.spyOn(configApi, 'fetchWards').mockResolvedValue([
      {
        wardId: '501',
        wardCode: 'W01',
        wardName: '心内科一病区',
        departmentId: '1001',
        genderPolicy: 'MIXED',
        isolationSupported: true,
        status: 'ACTIVE',
      },
    ])
    vi.spyOn(bedApi, 'fetchWardBeds').mockResolvedValue([
      {
        bedId: '701',
        wardId: '501',
        roomId: '601',
        roomNo: '801',
        bedCode: '801-01',
        bedType: 'STANDARD',
        status: 'AVAILABLE',
        isAddedBed: false,
      },
    ])
    vi.spyOn(bedApi, 'assignBed').mockRejectedValue(
      new ApiError({
        code: 50006,
        message: '目标床位已被占用或并发抢占',
        traceId: 'tr-bed-50006',
        timestamp: '2026-12-20T01:00:00Z',
      })
    )

    const board = useBedBoard()
    await board.loadWards()
    await board.selectWard('501')
    expect(board.beds.value).toHaveLength(1)

    await expect(
      board.assignBedToEncounter('9001', { bedId: '701', assignmentType: 'ADMISSION' })
    ).rejects.toBeInstanceOf(ApiError)
    expect(board.errorMessage.value).toContain('床位')
  })
})
