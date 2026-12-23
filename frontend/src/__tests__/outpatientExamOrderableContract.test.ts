import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import type { AxiosHeaders, InternalAxiosRequestConfig } from 'axios'
import { ApiError, http, resetApiClientForTests } from '../api/client'
import { InpatientErrorCode } from '../types/api'
import * as examApi from '../api/outpatientExam'
import type {
  ExamCatalogItem,
  ExamCatalogPage,
  ExamCatalogQuery,
} from '../api/outpatientExam'
import { useOutpatientExam } from '../composables/useOutpatientExam'

/**
 * AGY LI-CAT-01 / LI-CAT-02 检查项目可开状态前端契约测试
 * （依据 li_cat_orderable_adaptation_plan.md，严禁编码实现方删改断言）。
 */

function deferred<T>() {
  let resolve: (value: T) => void = () => undefined
  let reject: (reason?: unknown) => void = () => undefined
  const promise = new Promise<T>((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
}

function okEnvelope(config: InternalAxiosRequestConfig, data: unknown, status = 200) {
  return {
    data: {
      code: 200,
      message: '成功',
      data,
      traceId: 'tr-exam-orderable',
      timestamp: '2026-12-22T00:00:00Z',
    },
    status,
    statusText: 'OK',
    headers: {} as AxiosHeaders,
    config,
  }
}

function fullUrlOf(baseURL: string, url: string): string {
  const base = baseURL.replace(/\/+$/, '')
  if (/^https?:\/\//i.test(url) || url.startsWith(base + '/')) {
    return url
  }
  return `${base}${url.startsWith('/') ? '' : '/'}${url}`
}

function itemOf(overrides: Partial<ExamCatalogItem> = {}): ExamCatalogItem {
  return {
    medicalTechnologyId: '35',
    techName: '胸部CT',
    techType: 'CHECK',
    techPrice: 260,
    requiredEquipType: 'CT',
    departmentId: '1001',
    enabled: true,
    orderable: true,
    unavailableReason: null,
    ...overrides,
  }
}

function pageOf(items: ExamCatalogItem[], total = items.length): ExamCatalogPage {
  return { items, page: 1, size: 50, total }
}

beforeEach(() => {
  vi.restoreAllMocks()
})

afterEach(() => {
  vi.restoreAllMocks()
  resetApiClientForTests()
  http.defaults.adapter = undefined
  http.defaults.baseURL = '/api/inpatient/v1'
})

describe('LI-CAT-01/02 Outpatient Exam Orderable Contract', () => {
  it('fetchExamCatalog calls GET /exam-orders/catalog with query params and exposes orderable/unavailableReason types', async () => {
    let captured: InternalAxiosRequestConfig | null = null
    http.defaults.adapter = async (config) => {
      captured = config
      return okEnvelope(config, pageOf([
        itemOf(),
        itemOf({
          medicalTechnologyId: '37',
          techName: '核磁共振',
          techPrice: 580,
          orderable: false,
          unavailableReason: 'ALL_EQUIPMENT_MAINTENANCE',
        }),
        itemOf({
          medicalTechnologyId: '38',
          techName: '骨密度测定',
          techPrice: 120,
          requiredEquipType: 'BMD',
          orderable: false,
          unavailableReason: 'NO_EQUIPMENT',
        }),
      ], 3))
    }

    const query: ExamCatalogQuery = { techType: 'CHECK', keyword: 'CT', enabled: true, page: 1, size: 50 }
    const page: ExamCatalogPage = await examApi.fetchExamCatalog(query)

    expect(captured).not.toBeNull()
    expect((captured!.method ?? '').toUpperCase()).toBe('GET')
    expect(fullUrlOf(captured!.baseURL ?? '', captured!.url ?? ''))
      .toContain('/api/inpatient/v1/exam-orders/catalog')
    expect(captured!.params).toMatchObject({ techType: 'CHECK', keyword: 'CT', enabled: true, page: 1, size: 50 })
    expect(page.items).toHaveLength(3)
    expect(page.items[0].orderable).toBe(true)
    expect(page.items[0].unavailableReason).toBeNull()
    expect(page.items[1].orderable).toBe(false)
    expect(page.items[1].unavailableReason).toBe('ALL_EQUIPMENT_MAINTENANCE')
    expect(page.items[2].unavailableReason).toBe('NO_EQUIPMENT')

    const source = readFileSync(resolve(__dirname, '../api/outpatientExam.ts'), 'utf8')
    expect(source).toContain('fetchExamCatalog')
    expect(source).toContain('/exam-orders/catalog')
    expect(source).toContain('orderable')
    expect(source).toContain('unavailableReason')
  })

  it('useOutpatientExam.loadCatalog loads items, keeps prior items and records catalogError on failure without throwing', async () => {
    const station = useOutpatientExam()
    expect(Array.isArray(station.catalogItems.value)).toBe(true)
    expect(station.catalogLoading.value).toBe(false)
    expect(station.catalogError.value).toBe('')

    const spy = vi.spyOn(examApi, 'fetchExamCatalog')
      .mockResolvedValueOnce(pageOf([itemOf()]))
      .mockRejectedValueOnce(new ApiError({
        code: InpatientErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE,
        message: '李组检查项目目录暂不可用',
        traceId: 'tr-catalog-fail',
        timestamp: '2026-12-22T00:00:00Z',
      }))

    await station.loadCatalog({ enabled: true, page: 1, size: 50 })
    expect(spy).toHaveBeenCalledWith({ enabled: true, page: 1, size: 50 })
    expect(station.catalogItems.value).toHaveLength(1)
    expect(station.catalogItems.value[0].medicalTechnologyId).toBe('35')
    expect(station.catalogError.value).toBe('')
    expect(station.catalogLoading.value).toBe(false)

    await expect(station.loadCatalog()).resolves.toBeUndefined()
    expect(station.catalogError.value).toContain('李组检查项目目录暂不可用')
    expect(station.catalogItems.value).toHaveLength(1)
    expect(station.catalogItems.value[0].medicalTechnologyId).toBe('35')
    expect(station.catalogLoading.value).toBe(false)
  })

  it('loadCatalog drops stale responses on rapid refresh and after dispose', async () => {
    const station = useOutpatientExam()
    const gateA = deferred<ExamCatalogPage>()
    const gateB = deferred<ExamCatalogPage>()
    const unknownReason = 'CUSTOM_REASON'

    const spy = vi.spyOn(examApi, 'fetchExamCatalog')
      .mockImplementationOnce(() => gateA.promise)
      .mockImplementationOnce(() => gateB.promise)

    const first = station.loadCatalog({ enabled: true })
    const second = station.loadCatalog({ enabled: true })
    expect(spy).toHaveBeenCalledTimes(2)
    expect(station.catalogLoading.value).toBe(true)

    gateB.resolve(pageOf([itemOf({ medicalTechnologyId: '36', techName: '心电图', orderable: false, unavailableReason: unknownReason })]))
    await second
    expect(station.catalogItems.value.map((item) => item.medicalTechnologyId)).toEqual(['36'])
    expect(station.catalogLoading.value).toBe(false)

    gateA.resolve(pageOf([itemOf({ medicalTechnologyId: '35' })]))
    await first
    expect(station.catalogItems.value.map((item) => item.medicalTechnologyId)).toEqual(['36'])

    // dispose 后迟到的目录响应不得回写
    const gateC = deferred<ExamCatalogPage>()
    spy.mockImplementationOnce(() => gateC.promise)
    const late = station.loadCatalog({ enabled: true })
    station.dispose()
    gateC.resolve(pageOf([itemOf({ medicalTechnologyId: '21', techName: '血常规', techType: 'INSPECTION', orderable: true })]))
    await late
    expect(station.catalogItems.value.map((item) => item.medicalTechnologyId)).toEqual(['36'])
    expect(station.catalogLoading.value).toBe(false)
  })

  it('OutpatientExamPanel removes hardcoded QUICK_EXAMS and renders orderable/unavailable states with auto catalog refresh', () => {
    const panel = readFileSync(
      resolve(__dirname, '../components/outpatient/OutpatientExamPanel.vue'),
      'utf8',
    )
    expect(panel).not.toContain('QUICK_EXAMS')
    expect(panel).toContain('loadCatalog')
    expect(panel).toContain('catalogItems')
    expect(panel).toContain('orderable')
    expect(panel).toContain('unavailableReason')
    expect(panel).toContain('ALL_EQUIPMENT_MAINTENANCE')
    expect(panel).toContain('NO_EQUIPMENT')
    expect(panel).toContain('DISABLED')
    expect(panel).toContain('不可开 · 仪器全部维修')
    expect(panel).toContain('不可开 · 无可用仪器')
    expect(panel).toContain('不可开 · 项目已停用')
    expect(panel).toContain('刷新可开状态')
    expect(panel).toContain(':disabled')
    // 挂载加载 + 建单失败自动刷新，至少出现两处 loadCatalog 调用
    expect((panel.match(/loadCatalog/g) ?? []).length).toBeGreaterThanOrEqual(2)
  })
})
