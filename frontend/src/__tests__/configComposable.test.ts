import { describe, it, expect, vi, beforeEach } from 'vitest'
import { useConfig } from '../composables/useConfig'
import * as configApi from '../api/config'
import { ApiError } from '../api/client'

/**
 * AGY T1B 前端基础配置 Composable 契约红灯测试（严禁 Grok 删改断言）：
 * 验证 View -> composable -> api/config 单向调用链、加载状态与结构化 ApiError 透出。
 */
describe('useConfig Composable Contract', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  it('loads room types, care levels, wards, templates and pathways via api/config', async () => {
    vi.spyOn(configApi, 'fetchRoomTypes').mockResolvedValue([
      { roomTypeId: '1', typeCode: 'SINGLE', typeName: '单人间', bedCount: 1, dailyFee: 200, status: 'ACTIVE' }
    ])
    vi.spyOn(configApi, 'fetchCareLevels').mockResolvedValue([
      { careLevelId: '10', levelCode: 'L1', levelName: '一级护理', levelOrder: 2, dailyFee: 80, status: 'ACTIVE' }
    ])
    vi.spyOn(configApi, 'fetchWards').mockResolvedValue([
      { wardId: '100', wardCode: 'W01', wardName: '心内科一病区', departmentId: '1001', genderPolicy: 'MIXED', isolationSupported: true, status: 'ACTIVE' }
    ])
    vi.spyOn(configApi, 'fetchEmrTemplates').mockResolvedValue([])
    vi.spyOn(configApi, 'fetchClinicalPathways').mockResolvedValue([])

    const cfg = useConfig()
    await cfg.loadAll()

    expect(cfg.loading.value).toBe(false)
    expect(cfg.errorMessage.value).toBe('')
    expect(cfg.roomTypes.value).toHaveLength(1)
    expect(cfg.careLevels.value).toHaveLength(1)
    expect(cfg.wards.value).toHaveLength(1)
  })

  it('captures ApiError message and code when save fails (e.g., 403/50003 or 409/50008)', async () => {
    vi.spyOn(configApi, 'createRoomType').mockRejectedValue(
      new ApiError({
        code: 50003,
        message: '无权限、越权或数据范围不符',
        traceId: 'tr-cfg-403',
        timestamp: '2026-12-20T09:00:00Z',
      })
    )

    const cfg = useConfig()
    await expect(
      cfg.saveRoomType({
        typeCode: 'DOUBLE',
        typeName: '双人间',
        bedCount: 2,
        dailyFee: 120,
        status: 'ACTIVE'
      })
    ).rejects.toBeInstanceOf(ApiError)
    expect(cfg.errorMessage.value).toContain('无权限')
  })
})
