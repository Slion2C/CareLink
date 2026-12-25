import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useBedBoard } from '../composables/useBedBoard'
import * as bedApi from '../api/beds'
import * as configApi from '../api/config'
import * as encounterApi from '../api/encounters'
import type { TransferRecommendation } from '../api/beds'
import type { Encounter } from '../api/encounters'
import {
  addBedOptionDisabledHint,
  doctorTitleLabel,
  formatDailyFee,
  formatFeeDelta,
  isAddBedOptionDisabled,
  transferEngineLabel,
  transferScopeLabel,
} from '../components/beds/transferRecommendation'

const recommendation: TransferRecommendation = {
  recommendationId: 'rec-1',
  encounterId: '9001',
  engine: 'HYBRID',
  currentWardId: '501',
  currentWardName: '心内科一病区',
  currentDailyFee: 100,
  candidates: [
    {
      rank: 1,
      bedId: '702',
      bedCode: '902-01',
      roomId: '602',
      roomNo: '902',
      wardId: '502',
      wardName: '心内科二病区',
      departmentId: '1001',
      sameDepartment: true,
      sameWard: false,
      roomType: 'DOUBLE',
      score: 92,
      reasons: ['同科室专科匹配'],
      estimatedDailyFee: 80,
      dailyFeeDelta: -20,
      requiresChiefApproval: false,
      doctorCandidates: [
        {
          rank: 1,
          doctorId: '3002',
          doctorName: '王医生',
          departmentId: '1001',
          title: 'ATTENDING',
          specialtyMatch: ['心内科'],
          activePatientCount: 6,
          score: 88,
          reasons: ['专科匹配且在管患者较少'],
        },
      ],
    },
  ],
  addBedOptions: [
    {
      wardId: '502',
      wardName: '心内科二病区',
      departmentId: '1001',
      roomId: '602',
      roomNo: '902',
      canAdd: true,
      requiresChiefApproval: true,
      reason: '已达临时加床上限',
    },
  ],
  expiresAt: '2026-12-25T02:00:00Z',
  generatedAt: '2026-12-25T01:00:00Z',
}

function encounterFixture(): Encounter {
  return {
    encounterId: '9001',
    inpatientNo: 'ZY202612250001',
    applicationId: '101',
    patientId: '10001',
    status: 'IN_HOSPITAL',
    admittingDepartmentId: '1001',
    wardId: '502',
    bedId: '702',
    admissionType: 'OUTPATIENT',
    version: 4,
    createdAt: '2026-12-25T01:00:00Z',
  }
}

describe('useBedBoard transfer recommendation', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  it('runTransferRecommend passes body + idempotency key and stores result', async () => {
    const spy = vi.spyOn(bedApi, 'recommendTransfer').mockResolvedValue(recommendation)
    const board = useBedBoard()

    const result = await board.runTransferRecommend(
      '9001',
      { preferCostEfficient: true, includeAddBed: true },
      'key-rec-1',
    )

    expect(spy).toHaveBeenCalledWith(
      '9001',
      { preferCostEfficient: true, includeAddBed: true },
      'key-rec-1',
    )
    expect(result.recommendationId).toBe('rec-1')
    expect(board.transferRecommendation.value?.candidates[0].bedId).toBe('702')
    expect(board.saving.value).toBe(false)
  })

  it('confirmTransfer sends target doctor + recommendation id and refreshes beds/encounters', async () => {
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
    const fetchBeds = vi.spyOn(bedApi, 'fetchWardBeds').mockResolvedValue([])
    vi.spyOn(encounterApi, 'fetchEncounters').mockResolvedValue({
      items: [encounterFixture()],
      page: 1,
      size: 20,
      total: 1,
      pages: 1,
    })
    vi.spyOn(bedApi, 'recommendTransfer').mockResolvedValue(recommendation)
    const transfer = vi.spyOn(bedApi, 'transferEncounter').mockResolvedValue(encounterFixture())

    const board = useBedBoard()
    await board.loadWards()
    await board.selectWard('501')
    await board.runTransferRecommend('9001', { includeAddBed: true }, 'key-rec-2')
    fetchBeds.mockClear()

    const body = {
      targetDepartmentId: '1001',
      targetWardId: '502',
      targetBedId: '702',
      reason: '转入专科病区',
      version: 3,
      targetAttendingDoctorId: '3002',
      recommendationId: 'rec-1',
    }
    await board.confirmTransfer('9001', body, 'key-trf-1')

    expect(transfer).toHaveBeenCalledWith('9001', body, 'key-trf-1')
    expect(fetchBeds).toHaveBeenCalledWith('501')
    expect(board.encounters.value.length).toBeGreaterThan(0)
    expect(board.transferRecommendation.value).toBeNull()
  })

  it('createTempBedInWard creates in other ward without overwriting current board; createTempBed stays current-ward', async () => {
    const created = {
      bedId: '799',
      wardId: '502',
      roomId: '602',
      roomNo: '902',
      bedCode: '902-加1',
      bedType: 'TEMPORARY',
      status: 'AVAILABLE',
      isAddedBed: true,
    }
    const create = vi.spyOn(bedApi, 'createTemporaryBed').mockResolvedValue(created)
    const fetchBeds = vi.spyOn(bedApi, 'fetchWardBeds').mockResolvedValue([])

    const board = useBedBoard()
    await board.selectWard('501')
    fetchBeds.mockClear()

    const result = await board.createTempBedInWard(
      '502',
      { roomId: '602', bedCode: '902-加1', reason: '满床加床' },
      'key-tmp-1',
    )
    expect(create).toHaveBeenCalledWith(
      '502',
      { roomId: '602', bedCode: '902-加1', reason: '满床加床' },
      'key-tmp-1',
    )
    expect(result.bedId).toBe('799')
    // 跨病区加床不刷新/覆盖当前看板
    expect(fetchBeds).not.toHaveBeenCalled()

    await board.createTempBed({ roomId: '601', bedCode: '801-加1', reason: '本病区加床' }, 'key-tmp-2')
    expect(create).toHaveBeenLastCalledWith(
      '501',
      { roomId: '601', bedCode: '801-加1', reason: '本病区加床' },
      'key-tmp-2',
    )
    expect(fetchBeds).toHaveBeenCalledWith('501')
  })
})

describe('transfer recommendation pure helpers', () => {
  it('formats fee delta up/down/flat and derives from fees when delta missing', () => {
    expect(formatFeeDelta({ dailyFeeDelta: 30, estimatedDailyFee: 130 }, 100))
      .toEqual({ text: '较当前 +¥30.00/天', tone: 'up' })
    expect(formatFeeDelta({ dailyFeeDelta: -20.5, estimatedDailyFee: 79.5 }, 100))
      .toEqual({ text: '较当前 -¥20.50/天', tone: 'down' })
    expect(formatFeeDelta({ dailyFeeDelta: 0, estimatedDailyFee: 100 }, 100))
      .toEqual({ text: '与当前日费持平', tone: 'flat' })
    expect(formatFeeDelta({ dailyFeeDelta: null, estimatedDailyFee: 120 }, 100).tone).toBe('up')
    expect(formatFeeDelta({ dailyFeeDelta: null, estimatedDailyFee: null }, 100).tone).toBe('unknown')
    expect(formatDailyFee(80)).toBe('¥80.00')
    expect(formatDailyFee(null)).toBe('—')
  })

  it('labels engine, scope and doctor title in Chinese without English codes', () => {
    expect(transferEngineLabel('HYBRID')).toBe('智能排序')
    expect(transferEngineLabel('RULE')).toBe('规则排序')
    // 无候选如实标无候选，不冒充规则排序
    expect(transferEngineLabel('NONE')).toBe('无候选')
    expect(transferEngineLabel(undefined)).toBe('规则排序')
    expect(transferScopeLabel({ sameWard: true, sameDepartment: true })).toBe('同病区')
    expect(transferScopeLabel({ sameWard: false, sameDepartment: true })).toContain('同科室')
    expect(transferScopeLabel({ sameWard: false, sameDepartment: false })).toBe('跨科室调配')
    expect(doctorTitleLabel('CHIEF')).toBe('主任医师')
    expect(doctorTitleLabel('ATTENDING')).toBe('主治医师')
    expect(doctorTitleLabel('RESIDENT')).toBe('住院医师')
    expect(doctorTitleLabel(null)).toBe('医生')
  })

  it('disables chief-only add-bed options for non-chief roles', () => {
    const chiefOnly = { canAdd: true, requiresChiefApproval: true }
    expect(isAddBedOptionDisabled(chiefOnly, false)).toBe(true)
    expect(addBedOptionDisabledHint(chiefOnly, false)).toContain('只有主任医师可批')
    expect(isAddBedOptionDisabled(chiefOnly, true)).toBe(false)
    expect(isAddBedOptionDisabled({ canAdd: false, requiresChiefApproval: false }, true)).toBe(true)
    expect(isAddBedOptionDisabled({ canAdd: true, requiresChiefApproval: false }, false)).toBe(false)
  })

  it('BedBoardView exposes transfer recommendation entry and audit hint without raw engine code', () => {
    const source = readFileSync(resolve(__dirname, '../views/BedBoardView.vue'), 'utf-8')
    expect(source).toContain('调配建议')
    expect(source).toContain('当前病区已无空床')
    expect(source).toContain('费用优先')
    expect(source).toContain('不转交（保留现责任医生）')
    expect(source).toContain('创建临时床并转入')
    expect(source).toContain('本次调配将记录推荐编号与操作人')
    expect(source).not.toContain('HYBRID')
    // engine 只能经 transferEngineLabel 中文化后展示，不得直接插值上 UI
    expect(source).not.toMatch(/\{\{\s*transferRecommendation\?\.engine/)
    expect(source).toContain('transferEngineLabel(transferRecommendation.engine)')
    // engine=NONE（无候选）时隐藏排序来源标签，不显示「排序来源：无候选」
    expect(source).toContain("transferRecommendation.engine !== 'NONE'")
    expect(source).not.toContain('v-if="transferRecommendation">排序来源')
  })
})
