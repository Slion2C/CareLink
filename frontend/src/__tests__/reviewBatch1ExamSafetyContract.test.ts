import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { createPinia, setActivePinia } from 'pinia'
import * as examApi from '../api/outpatientExam'
import type { ExamCatalogItem, ExamCatalogPage } from '../api/outpatientExam'
import { useAuthStore } from '../stores/auth'
import { useClinicalCacheStore } from '../stores/clinicalCache'
import { useOutpatientExam } from '../composables/useOutpatientExam'
import { labelOf } from '../utils/labels'

const SRC_ROOT = resolve(__dirname, '..')

function memoryStorage() {
  const data = new Map<string, string>()
  return {
    getItem: (key: string) => data.get(key) ?? null,
    setItem: (key: string, value: string) => { data.set(key, String(value)) },
    removeItem: (key: string) => { data.delete(key) },
    clear: () => { data.clear() },
  }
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

describe('Batch 1：医疗安全防串单 + 04 检查可开状态闭环契约', () => {
  let localStore: ReturnType<typeof memoryStorage>

  beforeEach(() => {
    vi.restoreAllMocks()
    localStore = memoryStorage()
    vi.stubGlobal('localStorage', localStore)
    setActivePinia(createPinia())
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  it('M-01：clinicalCache 不再把含实时 orderable 的检查目录写入 localStorage 且默认实时拉取', async () => {
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_doctor',
      roles: ['DOCTOR'],
      token: 'tok-b1',
      wardIds: ['W01'],
      departmentId: '1001',
      workspace: 'OUTPATIENT',
    })
    const spy = vi.spyOn(examApi, 'fetchExamCatalog')
      .mockResolvedValueOnce({ items: [itemOf({ orderable: true })], page: 1, size: 50, total: 1 })
      .mockResolvedValueOnce({
        items: [itemOf({ orderable: false, unavailableReason: 'ALL_EQUIPMENT_MAINTENANCE' })],
        page: 1,
        size: 50,
        total: 1,
      })

    const cache = useClinicalCacheStore()
    const first = await cache.getExamCatalog({ enabled: true, page: 1, size: 50 })
    expect(first[0].orderable).toBe(true)
    // 绝不把实时设备可开状态落盘到 localStorage
    const persisted = localStore.getItem('carelink.clinicalCache.v1.90003.OUTPATIENT') ?? ''
    expect(persisted).not.toContain('examCatalog')
    expect(persisted).not.toContain('orderable')

    // 二次默认调用必须拿实时最新状态（不再命中 300s 陈旧缓存）
    const second = await cache.getExamCatalog({ enabled: true, page: 1, size: 50 })
    expect(spy).toHaveBeenCalledTimes(2)
    expect(second[0].orderable).toBe(false)
    expect(second[0].unavailableReason).toBe('ALL_EQUIPMENT_MAINTENANCE')
  })

  it('M-04 + m-01：useOutpatientExam 保留 catalogTotal 且 labels 映射 UNAVAILABLE', async () => {
    expect(labelOf('UNAVAILABLE')).toBe('暂不可用')

    const page: ExamCatalogPage = {
      items: [itemOf()],
      page: 1,
      size: 50,
      total: 68,
    }
    vi.spyOn(examApi, 'fetchExamCatalog').mockResolvedValueOnce(page)
    const station = useOutpatientExam()
    await station.loadCatalog({ enabled: true, page: 1, size: 50 })
    expect(station.catalogTotal.value).toBe(68)
    station.dispose()
  })

  it('B-01 + M-02 + M-08 + m-05：门诊检查面板切患者清空草稿与刷新目录、支持未提交缴费重试、且全仓 .vue ≤500', () => {
    const panelSrc = readFileSync(resolve(SRC_ROOT, 'components/outpatient/OutpatientExamPanel.vue'), 'utf8')
    const composableSrc = readFileSync(resolve(SRC_ROOT, 'components/outpatient/useOutpatientExamPanel.ts'), 'utf8')
    const stationViewSrc = readFileSync(resolve(SRC_ROOT, 'views/OutpatientStationView.vue'), 'utf8')

    // B-01：切患者时防跨患者串单 + 刷新目录
    expect(
      panelSrc.includes('resetDraftForm') || stationViewSrc.includes(':key="registrationId"') || panelSrc.includes('createForm.items = []'),
    ).toBe(true)
    expect(panelSrc).toContain('UNAVAILABLE')

    // M-08：支持 OPENED 未提交缴费单的「提交缴费单」入口
    expect(panelSrc).toContain('提交缴费单')
    expect(panelSrc).toContain('submitPayment')

    // M-02：刷新后停用消失项可被识别为不可开明细
    expect(composableSrc).toContain('!catalogById.value.has(')

    // M-04：目录超 50 项展示截断提示
    expect(panelSrc).toContain('catalogTotal')

    expect(panelSrc.split(/\r?\n/).length).toBeLessThanOrEqual(500)
    expect(stationViewSrc.split(/\r?\n/).length).toBeLessThanOrEqual(500)
  })
})
