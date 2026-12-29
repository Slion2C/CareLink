import { describe, expect, it } from 'vitest'
import {
  visibleWardsWithResponsible,
  wardCandidatesForActor,
  defaultWardForActor,
  responsibleWardsForEncounters,
  visibleWardsForActor,
} from '../utils/wardScope'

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

  it('doctor with unaligned department gets responsible ward as bed board default', () => {
    // 林知夏口径：登录科室 201、wardIds 未下发、本地病区科室 1001，按科室过滤为空
    const doctor = { wardIds: [], departmentId: '201', roles: ['DOCTOR', 'ATTENDING'] }
    expect(visibleWardsForActor(wards, doctor)).toEqual([])
    const encounters = [{ wardId: '11', admittingDepartmentId: '1001', status: 'IN_HOSPITAL' }]
    expect(responsibleWardsForEncounters(wards, encounters)).toEqual([wards[0]])
    expect(visibleWardsWithResponsible(wards, doctor, encounters)).toEqual([wards[0]])
    expect(defaultWardForActor(wards, doctor, encounters)).toEqual(wards[0])
  })

  it('pre-admission encounter maps to ward of admitting department', () => {
    const encounters = [{ wardId: null, admittingDepartmentId: '1002', status: 'PRE_ADMISSION' }]
    expect(responsibleWardsForEncounters(wards, encounters)).toEqual([wards[1]])
  })

  it('default ward prefers responsible ward over department ward', () => {
    const doctor = { wardIds: [], departmentId: '1001', roles: ['DOCTOR'] }
    const encounters = [{ wardId: '12', admittingDepartmentId: '1002', status: 'IN_HOSPITAL' }]
    expect(visibleWardsWithResponsible(wards, doctor, encounters)).toEqual([wards[0], wards[1]])
    expect(defaultWardForActor(wards, doctor, encounters)).toEqual(wards[1])
  })

  it('doctor without responsible patients still has no bed board ward', () => {
    const doctor = { wardIds: [], departmentId: '201', roles: ['DOCTOR'] }
    expect(visibleWardsWithResponsible(wards, doctor, [])).toEqual([])
    expect(defaultWardForActor(wards, doctor, [])).toBeUndefined()
  })

  it('ward candidates put responsible ward first for critical/handover default', () => {
    const doctor = { wardIds: [], departmentId: '201', roles: ['DOCTOR', 'ATTENDING'] }
    const encounters = [
      { wardId: '12', admittingDepartmentId: '1002', status: 'IN_HOSPITAL' },
      { wardId: '11', admittingDepartmentId: '1001', status: 'PENDING_DISCHARGE' },
    ]
    // 责任病区按病区列表序，首个即默认；其余可选病区顺延尝试
    expect(wardCandidatesForActor(wards, doctor, encounters)).toEqual([wards[0], wards[1]])
    expect(wardCandidatesForActor(wards, doctor, [])).toEqual([])
  })

  it('admin and QC see all wards', () => {
    expect(visibleWardsForActor(wards, { wardIds: [], roles: ['QC_OFFICER'] })).toEqual(wards)
    expect(visibleWardsForActor(wards, { wardIds: [], roles: ['ADMIN'] })).toEqual(wards)
  })
})
