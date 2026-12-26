import { describe, it, expect, vi, beforeEach } from 'vitest'
import {
  naturalCompare,
  nursingTaskOrderWeight,
  sortNursingTasks,
  sortPatientsByBed,
} from '../utils/listOrdering'
import { PATIENT_LIST_PAGE_SIZE } from '../api/encounters'
import * as encounterApi from '../api/encounters'
import * as admissionApi from '../api/admissions'
import * as bedApi from '../api/beds'
import * as nursingApi from '../api/nursing'
import { useWorkbench } from '../composables/useWorkbench'
import { useBedBoard } from '../composables/useBedBoard'
import { useNursing } from '../composables/useNursing'
import { filterEncounters } from '../components/workbench/workbenchHelpers'
import type { Encounter } from '../api/encounters'
import type { BedResource } from '../api/config'

/**
 * 第二批第 4+5 项：护理任务状态权重排序/分页拉全 + 患者列表床位序/各页上限统一。
 * 后端排序为准，前端规则与后端一致。
 */
describe('list ordering fix batch2', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  it('naturalCompare orders bed codes numerically (2床 < 10床, 501-2 < 501-10)', () => {
    expect(naturalCompare('2床', '10床')).toBeLessThan(0)
    expect(naturalCompare('501-2', '501-10')).toBeLessThan(0)
    expect(naturalCompare('501-01', '501-02')).toBeLessThan(0)
    expect(naturalCompare('A2', 'A10')).toBeLessThan(0)
    expect(naturalCompare('10床', '2床')).toBeGreaterThan(0)
  })

  it('sortPatientsByBed puts no-bed last by earliest admission, keeps backend order if bed map incomplete', () => {
    const patients = [
      { encounterId: '1', bedId: '11', admissionTime: '2026-12-24T00:00:00Z', createdAt: '2026-12-24T00:00:00Z' },
      { encounterId: '2', bedId: '12', admissionTime: '2026-12-20T00:00:00Z', createdAt: '2026-12-20T00:00:00Z' },
      { encounterId: '3', bedId: null, admissionTime: '2026-12-25T00:00:00Z', createdAt: '2026-12-25T00:00:00Z' },
      { encounterId: '4', bedId: null, admissionTime: '2026-12-21T00:00:00Z', createdAt: '2026-12-21T00:00:00Z' },
    ]
    const codes: Record<string, string> = { '11': '10床', '12': '2床' }
    const sorted = sortPatientsByBed(patients, (p) => (p.bedId ? codes[p.bedId] : null))
    expect(sorted.map((p) => p.encounterId)).toEqual(['2', '1', '4', '3'])

    // 床位目录不完整（有 bedId 解析不到床号）时不误沉底，保持后端顺序
    const incomplete = sortPatientsByBed(patients, () => null)
    expect(incomplete.map((p) => p.encounterId)).toEqual(['1', '2', '3', '4'])
  })

  it('filterEncounters syncs workbench list to bed natural order', () => {
    const encounter = (id: string, bedId: string | null): Encounter => ({
      encounterId: id,
      inpatientNo: `IP-${id}`,
      applicationId: '1',
      patientId: `P-${id}`,
      status: 'IN_HOSPITAL',
      admittingDepartmentId: '1',
      bedId,
      admissionType: 'ELECTIVE',
      admissionTime: '2026-12-20T00:00:00Z',
      version: 1,
      createdAt: '2026-12-20T00:00:00Z',
    })
    const bed = (bedId: string, bedCode: string): BedResource => ({
      bedId, wardId: '1', roomId: '1', bedCode, bedType: 'STANDARD', status: 'OCCUPIED', isAddedBed: false,
    })
    const bedMap = new Map([['11', bed('11', '10床')], ['12', bed('12', '2床')]])
    const rows = filterEncounters(
      [encounter('1', '11'), encounter('2', '12'), encounter('3', null)],
      { status: 'ALL', keyword: '' },
      bedMap,
      new Map(),
    )
    expect(rows.map((r) => r.encounterId)).toEqual(['2', '1', '3'])
  })

  it('nursing weight: overdue -> pending -> in-progress -> completed sunk, plannedAt asc inside', () => {
    const now = Date.parse('2026-12-25T04:00:00Z')
    expect(nursingTaskOrderWeight({ status: 'PENDING', plannedAt: '2026-12-25T02:00:00Z' }, now)).toBe(0)
    expect(nursingTaskOrderWeight({ status: 'DELAYED', plannedAt: '2026-12-25T02:00:00Z' }, now)).toBe(0)
    expect(nursingTaskOrderWeight({ status: 'PENDING', plannedAt: '2026-12-25T06:00:00Z' }, now)).toBe(1)
    expect(nursingTaskOrderWeight({ status: 'IN_PROGRESS', plannedAt: '2026-12-25T06:00:00Z' }, now)).toBe(2)
    expect(nursingTaskOrderWeight({ status: 'COMPLETED', plannedAt: '2026-12-25T00:00:00Z' }, now)).toBe(3)

    const sorted = sortNursingTasks([
      { taskId: '1', status: 'COMPLETED', plannedAt: '2026-12-25T00:00:00Z' },
      { taskId: '2', status: 'PENDING', plannedAt: '2026-12-25T06:00:00Z' },
      { taskId: '3', status: 'ASSIGNED', plannedAt: '2026-12-25T02:00:00Z' },
      { taskId: '4', status: 'IN_PROGRESS', plannedAt: '2026-12-25T05:00:00Z' },
    ], now)
    expect(sorted.map((t) => t.taskId)).toEqual(['3', '2', '4', '1'])
  })

  it('useNursing fetches all pages so completed first page cannot crowd out pending', async () => {
    const completed = Array.from({ length: 50 }, (_, i) => ({
      taskId: `c${i}`, status: 'COMPLETED', plannedAt: '2026-12-25T00:00:00Z', version: 1,
    }))
    const spy = vi.spyOn(nursingApi, 'fetchNursingTasks').mockImplementation(async (_wardId, query) => {
      if (query.page === 2) {
        return {
          items: [{ taskId: 'p1', status: 'PENDING', plannedAt: '2999-01-01T00:00:00Z', version: 1 }],
          page: 2, size: 50, total: 51, pages: 2,
        }
      }
      return { items: completed, page: 1, size: 50, total: 51, pages: 2 }
    })
    vi.spyOn(nursingApi, 'fetchWorkload').mockResolvedValue([])

    const state = useNursing()
    state.selectedWardId.value = '1'
    await state.reload()

    expect(spy).toHaveBeenCalledTimes(2)
    expect(state.tasks.value).toHaveLength(51)
    expect(state.tasks.value[0]?.taskId).toBe('p1')
  })

  it('workbench and bed board use the unified patient list page size', async () => {
    expect(PATIENT_LIST_PAGE_SIZE).toBe(50)
    const sizes: Array<number | undefined> = []
    vi.spyOn(encounterApi, 'fetchEncounters').mockImplementation(async (query) => {
      sizes.push(query?.size)
      return { items: [], page: 1, size: query?.size ?? 0, total: 0, pages: 0 }
    })
    vi.spyOn(admissionApi, 'fetchApplications').mockResolvedValue({
      items: [], page: 1, size: 1, total: 0, pages: 0,
    })
    vi.spyOn(bedApi, 'fetchBedAvailability').mockResolvedValue({
      items: [], page: 1, size: 1, total: 0, pages: 0,
    })

    await useWorkbench().loadOverview()
    await useBedBoard().loadEncounters()

    expect(sizes).toEqual([50, 50, 50, 50])
  })
})
