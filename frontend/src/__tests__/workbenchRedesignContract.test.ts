import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import type { BedResource, Ward } from '../api/config'
import type { Encounter } from '../api/encounters'
import {
  computeBedSummary,
  filterEncounters,
  formatAdmissionType,
  formatBedDisplay,
  formatEncounterStatus,
  formatRoleLabels,
  summarizeDiagnoses,
} from '../components/workbench/workbenchHelpers'

const SAMPLE_WARDS: Ward[] = [
  {
    wardId: '2001',
    wardCode: 'W01',
    wardName: '内科一病区',
    departmentId: '1001',
    genderPolicy: 'MIXED',
    isolationSupported: false,
    status: 'ACTIVE',
  },
]

const SAMPLE_BEDS: BedResource[] = [
  {
    bedId: '2135601588222312449',
    wardId: '2001',
    roomId: '3001',
    roomNo: '501',
    bedCode: '501-01',
    bedType: 'STANDARD',
    status: 'OCCUPIED',
    isAddedBed: false,
    currentEncounterId: '9001',
  },
  {
    bedId: '2135601588222312450',
    wardId: '2001',
    roomId: '3001',
    roomNo: '501',
    bedCode: '501-02',
    bedType: 'STANDARD',
    status: 'AVAILABLE',
    isAddedBed: false,
  },
  {
    bedId: '2135601588222312451',
    wardId: '2001',
    roomId: '3002',
    roomNo: '502',
    bedCode: '502-01',
    bedType: 'STANDARD',
    status: 'RESERVED',
    isAddedBed: false,
  },
  {
    bedId: '2135601588222312452',
    wardId: '2001',
    roomId: '3002',
    roomNo: '502',
    bedCode: '502-02',
    bedType: 'STANDARD',
    status: 'CLEANING',
    isAddedBed: false,
  },
]

const SAMPLE_ENCOUNTERS: Encounter[] = [
  {
    encounterId: '9001',
    inpatientNo: 'IP-20261223-1001',
    applicationId: '101',
    patientId: '10001',
    status: 'IN_HOSPITAL',
    admittingDepartmentId: '1001',
    wardId: '2001',
    bedId: '2135601588222312449',
    attendingDoctorId: '3001',
    residentDoctorId: null,
    admissionType: 'ELECTIVE',
    admissionDiagnosisName: '社区获得性肺炎',
    admissionTime: '2026-12-23T05:01:00Z',
    expectedDischargeDate: '2026-12-26',
    version: 1,
    createdAt: '2026-12-23T05:01:00Z',
  },
  {
    encounterId: '9002',
    inpatientNo: 'IP-20261224-1002',
    applicationId: '102',
    patientId: '10002',
    status: 'PRE_ADMISSION',
    admittingDepartmentId: '1001',
    wardId: '2001',
    bedId: null,
    attendingDoctorId: '3002',
    residentDoctorId: '3005',
    admissionType: 'EMERGENCY',
    admissionDiagnosisName: '急性冠状动脉综合征',
    version: 1,
    createdAt: '2026-12-23T06:00:00Z',
  },
  {
    encounterId: '9003',
    inpatientNo: 'IP-20261221-1003',
    applicationId: '103',
    patientId: '10003',
    status: 'IN_HOSPITAL',
    admittingDepartmentId: '1001',
    wardId: '2001',
    bedId: '2135601588222312450',
    attendingDoctorId: '3001',
    admissionType: 'TRANSFER',
    admissionDiagnosisName: '社区获得性肺炎',
    version: 1,
    createdAt: '2026-12-23T07:00:00Z',
  },
]

describe('inpatient workbench redesign contract', () => {
  it('resolves snowflake bedId to readable bedCode and wardName, and safely truncates unknown long IDs', () => {
    const bedMap = new Map(SAMPLE_BEDS.map((item) => [item.bedId, item]))
    const wardMap = new Map(SAMPLE_WARDS.map((item) => [item.wardId, item]))

    const resolved = formatBedDisplay('2135601588222312449', '2001', bedMap, wardMap)
    expect(resolved.bedLabel).toBe('501-01')
    expect(resolved.wardLabel).toBe('内科一病区')
    expect(resolved.isFallbackId).toBe(false)
    expect(resolved.rawBedId).toBe('2135601588222312449')

    const unassigned = formatBedDisplay(null, '2001', bedMap, wardMap)
    expect(unassigned.bedLabel).toBe('未分床')
    expect(unassigned.wardLabel).toBe('内科一病区')
    expect(unassigned.isFallbackId).toBe(false)
    expect(unassigned.rawBedId).toBeNull()

    const fallback = formatBedDisplay('2135601588222319999', '2001', bedMap, wardMap)
    expect(fallback.isFallbackId).toBe(true)
    expect(fallback.rawBedId).toBe('2135601588222319999')
    expect(fallback.bedLabel).not.toContain('2135601588222319999')
    expect(fallback.bedLabel).toContain('9999')
  })

  it('maps role codes, encounter statuses, and admission types into clean Chinese labels', () => {
    expect(formatRoleLabels(['DOCTOR', 'RESIDENT'])).toEqual(['医生', '住院医师'])
    expect(formatRoleLabels(['HEAD_NURSE', 'QC_OFFICER'])).toEqual(['护士长', '质控员'])
    expect(formatRoleLabels([])).toEqual([])

    expect(formatEncounterStatus('IN_HOSPITAL')).toEqual({ label: '在院', tone: 'success' })
    expect(formatEncounterStatus('PRE_ADMISSION')).toEqual({ label: '预住院', tone: 'warning' })
    expect(formatEncounterStatus('PENDING_ACCEPT')).toEqual({ label: '待接收', tone: 'info' })
    expect(formatEncounterStatus('DISCHARGED')).toEqual({ label: '已出院', tone: 'neutral' })

    expect(formatAdmissionType('ELECTIVE')).toBe('择期')
    expect(formatAdmissionType('EMERGENCY')).toBe('急诊')
    expect(formatAdmissionType('TRANSFER')).toBe('转入')
    expect(formatAdmissionType('REFERRAL')).toBe('转诊')
  })

  it('filters encounters by status and keyword across inpatientNo, patientId, diagnosis, bedCode and wardName', () => {
    const bedMap = new Map(SAMPLE_BEDS.map((item) => [item.bedId, item]))
    const wardMap = new Map(SAMPLE_WARDS.map((item) => [item.wardId, item]))

    expect(filterEncounters(SAMPLE_ENCOUNTERS, { status: 'ALL', keyword: '' }, bedMap, wardMap)).toHaveLength(3)
    expect(filterEncounters(SAMPLE_ENCOUNTERS, { status: 'PRE_ADMISSION', keyword: '' }, bedMap, wardMap))
      .toHaveLength(1)
    expect(filterEncounters(SAMPLE_ENCOUNTERS, { status: 'ALL', keyword: '501-01' }, bedMap, wardMap)
      .map((item) => item.inpatientNo)).toEqual(['IP-20261223-1001'])
    expect(filterEncounters(SAMPLE_ENCOUNTERS, { status: 'ALL', keyword: '冠状动脉' }, bedMap, wardMap)
      .map((item) => item.patientId)).toEqual(['10002'])
    expect(filterEncounters(SAMPLE_ENCOUNTERS, { status: 'IN_HOSPITAL', keyword: 'ip-20261221-1003' }, bedMap, wardMap)
      .map((item) => item.encounterId)).toEqual(['9003'])
  })

  it('computes accurate bed occupancy summary and diagnosis distribution without NaN on empty states', () => {
    const fromBeds = computeBedSummary(1, 2, SAMPLE_BEDS)
    expect(fromBeds).toEqual({
      occupied: 1,
      available: 1,
      reserved: 1,
      unavailable: 1,
      total: 4,
      occupancyRate: 25,
    })

    const fallback = computeBedSummary(1, 2, [])
    expect(fallback).toEqual({
      occupied: 1,
      available: 2,
      reserved: 0,
      unavailable: 0,
      total: 3,
      occupancyRate: 33,
    })

    const zero = computeBedSummary(0, 0, [])
    expect(zero.occupancyRate).toBe(0)
    expect(Number.isNaN(zero.occupancyRate)).toBe(false)

    const diagnoses = summarizeDiagnoses(SAMPLE_ENCOUNTERS, 6)
    expect(diagnoses).toEqual([
      { name: '社区获得性肺炎', count: 2, percent: 67 },
      { name: '急性冠状动脉综合征', count: 1, percent: 33 },
    ])
    expect(summarizeDiagnoses([], 6)).toEqual([])
  })

  it('enforces WorkbenchHomeView and WorkbenchDashboard redesign invariants in source', () => {
    const homeSource = readFileSync(
      resolve(__dirname, '../views/WorkbenchHomeView.vue'),
      'utf8',
    )
    const dashboardSource = readFileSync(
      resolve(__dirname, '../components/WorkbenchDashboard.vue'),
      'utf8',
    )

    // 去除重复请求与口径撞车的待办文案
    expect(homeSource).not.toContain("from '@/api/admissions'")
    expect(homeSource).not.toContain('待接收住院记录')

    // 接入床位解析、中文角色与跨页上下文联动
    expect(homeSource).toContain('formatBedDisplay')
    expect(homeSource).toContain('formatRoleLabels')
    expect(homeSource).toContain('useInpatientContextStore')
    expect(homeSource).toContain('useEmrEditorStore')

    // 保留全部 6 项住院详情写操作、幂等键与角色权限
    for (const token of [
      'stableWriteKey',
      'canAdmit',
      'canTransferOrReissue',
      'canRecommendDoctor',
      'canAssignDoctor',
      'canAcceptDoctor',
      'workbench.admit(',
      'workbench.transfer(',
      'workbench.reissue(',
      'workbench.recommendDoctor(',
      'workbench.assignDoctor(',
      'workbench.acceptDoctor(',
    ]) {
      expect(homeSource).toContain(token)
    }

    // 废弃重叠的旧 ECharts gauge 与默认蓝色，接入新聚合纯函数
    expect(dashboardSource).not.toContain("type: 'gauge'")
    expect(dashboardSource).not.toContain('#5470c6')
    expect(dashboardSource).toContain('computeBedSummary')
    expect(dashboardSource).toContain('summarizeDiagnoses')
  })
})
