import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import type { Encounter } from '../api/encounters'
import { filterOrderPatientCards } from '../components/orders/orderPatientCards'

/**
 * AGY 住院医嘱页患者卡片与卡片内开立医嘱契约测试
 * （严禁编码实现方删改断言）。
 */

function encounterOf(overrides: Partial<Encounter> = {}): Encounter {
  return {
    encounterId: 'enc-1',
    inpatientNo: 'IP20261220001',
    applicationId: 'app-1',
    patientId: '10001',
    status: 'IN_HOSPITAL',
    admittingDepartmentId: '1001',
    wardId: 'W01',
    roomId: 'R01',
    bedId: 'bed-501-01',
    attendingDoctorId: '3001',
    residentDoctorId: '3002',
    primaryNurseId: '4010',
    careLevelId: null,
    insuranceType: null,
    severity: null,
    admissionType: 'ELECTIVE',
    admissionDiagnosisCode: null,
    admissionDiagnosisName: '急性支气管炎',
    admissionTime: '2026-12-20T02:00:00Z',
    expectedDischargeDate: null,
    dischargeTime: null,
    replacedByEncounterId: null,
    reissueReason: null,
    version: 0,
    createdAt: '2026-12-20T02:00:00Z',
    sourceRegistrationId: null,
    ...overrides,
  }
}

describe('Order Patient Cards Contract', () => {
  it('filterOrderPatientCards filters by inpatientNo, patientId, diagnosis, ward, bed and doctor', () => {
    const encounters = [
      encounterOf(),
      encounterOf({
        encounterId: 'enc-2',
        inpatientNo: 'IP20261220002',
        patientId: '10002',
        wardId: 'W02',
        bedId: 'bed-502-03',
        admissionDiagnosisName: '冠心病',
        attendingDoctorId: '3004',
      }),
      encounterOf({
        encounterId: 'enc-3',
        inpatientNo: 'IP20261220003',
        patientId: '10005',
        wardId: 'W01',
        bedId: null,
        admissionDiagnosisName: '2型糖尿病',
      }),
    ]

    expect(filterOrderPatientCards(encounters, { keyword: '' })).toHaveLength(3)
    expect(filterOrderPatientCards(encounters, { keyword: '   ' })).toHaveLength(3)
    expect(filterOrderPatientCards(encounters, { keyword: 'IP20261220002' }).map((e) => e.encounterId))
      .toEqual(['enc-2'])
    expect(filterOrderPatientCards(encounters, { keyword: '10005' }).map((e) => e.encounterId))
      .toEqual(['enc-3'])
    expect(filterOrderPatientCards(encounters, { keyword: '冠心病' }).map((e) => e.encounterId))
      .toEqual(['enc-2'])
    expect(filterOrderPatientCards(encounters, { keyword: 'w02' }).map((e) => e.encounterId))
      .toEqual(['enc-2'])
    expect(filterOrderPatientCards(encounters, { keyword: '502-03' }).map((e) => e.encounterId))
      .toEqual(['enc-2'])
    expect(filterOrderPatientCards(encounters, { keyword: '3004' }).map((e) => e.encounterId))
      .toEqual(['enc-2'])
    expect(filterOrderPatientCards(encounters, { keyword: '无匹配' })).toEqual([])
  })

  it('filterOrderPatientCards supports ward filter combined with keyword', () => {
    const encounters = [
      encounterOf(),
      encounterOf({ encounterId: 'enc-2', wardId: 'W02', admissionDiagnosisName: '冠心病' }),
      encounterOf({ encounterId: 'enc-3', wardId: 'W01', admissionDiagnosisName: '2型糖尿病' }),
    ]

    expect(filterOrderPatientCards(encounters, { keyword: '', wardId: 'W01' }).map((e) => e.encounterId))
      .toEqual(['enc-1', 'enc-3'])
    expect(filterOrderPatientCards(encounters, { keyword: '糖尿病', wardId: 'W01' }).map((e) => e.encounterId))
      .toEqual(['enc-3'])
    expect(filterOrderPatientCards(encounters, { keyword: '', wardId: 'W01' }).every((e) => e.wardId === 'W01'))
      .toBe(true)
    expect(filterOrderPatientCards(encounters, { keyword: '', wardId: '' })).toHaveLength(3)
    // 不修改原始列表
    expect(encounters).toHaveLength(3)
  })

  it('OrderManagementView renders filterable patient cards and opens order dialog per card', () => {
    const view = readFileSync(
      resolve(__dirname, '../views/OrderManagementView.vue'),
      'utf8',
    )
    expect(view).toContain('filterOrderPatientCards')
    expect(view).toContain('filteredPatientEncounters')
    expect(view).toContain('patientKeyword')
    expect(view).toContain('wardFilter')
    expect(view).toContain('患者卡片')
    // 每张患者卡片上直接有开立医嘱入口，点击调用按该患者打开弹窗
    expect(view).toMatch(/患者卡片|patient-cards|patient-card-grid/)
    expect(view).toMatch(/v-for="[^"]*encounter[^"]*filteredPatientEncounters/)
    expect(view).toContain('openCreateFor(encounter)')
    expect(view).toContain('开立医嘱')
    expect(view).toContain('openCreateFor')
    expect(view).toContain('encounter.encounterId')
    expect(view).toContain('orders.selectedEncounterId.value = encounter.encounterId')
    // 筛选输入与病区筛选
    expect(view).toMatch(/placeholder="[^"]*筛选患者/)
    expect(view).toMatch(/v-model(\.trim)?="patientKeyword"/)
    expect(view).toMatch(/v-model="wardFilter"/)
    // 已选患者卡片高亮 + 弹窗绑定当前患者
    expect(view).toContain("is-selected")
    expect(view).toContain('selectedEncounter')
    expect(view).toContain('开立医嘱 ·')
    // 保留既有医嘱列表筛选、拆分预览、正式开立并提交能力
    expect(view).toContain('statusFilter')
    expect(view).toContain('typeFilter')
    expect(view).toContain('拆分预览')
    expect(view).toContain('正式开立并提交')
    expect(view).toContain('createFormal')
  })
})
