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

  it('ordinary nurse without wardIds sees all local ACTIVE wards (ward-level read)', () => {
    expect(visibleWardsForActor(wards, { wardIds: [], departmentId: '1001', roles: ['NURSE'] }))
      .toEqual([wards[0], wards[1]])
    // 科室未对齐（201 vs 本地 1001）：病区级读仍可见本地 ACTIVE 病区
    expect(visibleWardsForActor(wards, { wardIds: [], departmentId: '201', roles: ['NURSE'] }))
      .toEqual([wards[0], wards[1]])
    // wardIds 非空尊重授权
    expect(visibleWardsForActor(wards, { wardIds: ['W02'], departmentId: '201', roles: ['NURSE'] }))
      .toEqual([wards[1]])
  })

  it('admin and QC see all wards', () => {
    expect(visibleWardsForActor(wards, { wardIds: [], roles: ['QC_OFFICER'] })).toEqual(wards)
    expect(visibleWardsForActor(wards, { wardIds: [], roles: ['ADMIN'] })).toEqual(wards)
  })
})
