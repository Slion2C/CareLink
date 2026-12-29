import { describe, expect, it } from 'vitest'
import { visibleWardsForActor } from '../utils/wardScope'

const wards = [
  { wardId: '11', wardCode: 'W01', departmentId: '1001', status: 'ACTIVE' },
  { wardId: '12', wardCode: 'W02', departmentId: '1002', status: 'ACTIVE' },
  { wardId: '13', wardCode: 'W03', departmentId: '1001', status: 'INACTIVE' },
]

describe('ward scope', () => {
  it('head nurse without wardIds sees all local ACTIVE wards', () => {
    expect(visibleWardsForActor(wards, { wardIds: [], departmentId: '201', roles: ['HEAD_NURSE'] }))
      .toEqual([wards[0], wards[1]])
  })

  it('restricted head nurse respects wardIds', () => {
    expect(visibleWardsForActor(wards, { wardIds: ['W02'], departmentId: '201', roles: ['HEAD_NURSE'] }))
      .toEqual([wards[1]])
  })

  it('ordinary nurse without wardIds falls back to department only, not all wards', () => {
    expect(visibleWardsForActor(wards, { wardIds: [], departmentId: '1001', roles: ['NURSE'] }))
      .toEqual([wards[0]])
    // 科室未对齐（201 vs 本地 1001）：无授权病区，页面显式提示不撞首病区
    expect(visibleWardsForActor(wards, { wardIds: [], departmentId: '201', roles: ['NURSE'] }))
      .toEqual([])
  })

  it('admin and QC see all wards', () => {
    expect(visibleWardsForActor(wards, { wardIds: [], roles: ['QC_OFFICER'] })).toEqual(wards)
    expect(visibleWardsForActor(wards, { wardIds: [], roles: ['ADMIN'] })).toEqual(wards)
  })
})
