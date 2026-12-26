import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import type { EmrPatientBox } from '../api/emr'
import { filterEmrPatientBoxes } from '../components/emr/emrPatientTimeline'

/**
 * AGY 电子病历患者盒子搜索契约测试：
 * 患者盒子区提供按患者姓名（兼容患者编号/住院号/诊断）的关键词搜索，
 * 过滤不修改原数组、空关键词返回全部、无匹配返回空，视图展示搜索框与无匹配空态。
 * 严禁编码实现方删改断言。
 */

function boxOf(overrides: Partial<EmrPatientBox> = {}): EmrPatientBox {
  return {
    patientId: '10001',
    patientName: '张心内',
    encounterId: 'enc-1',
    inpatientNo: 'IP-20261223-1001',
    wardId: 'W01',
    bedId: '501-01',
    admissionDiagnosisName: '社区获得性肺炎',
    admissionTime: '2026-12-21T02:00:00Z',
    status: 'IN_HOSPITAL',
    allergyStatus: 'NONE_KNOWN',
    recordCount: 7,
    latestRecordDate: '2026-12-23',
    latestRecordTitle: '日常病程记录（入院第2天）',
    latestRecordStatus: 'DRAFT',
    latestRecordEmrCategory: 'INPATIENT',
    ...overrides,
  }
}

describe('EMR Patient Search Contract', () => {
  it('filterEmrPatientBoxes filters by patient name, id, inpatientNo and diagnosis safely', () => {
    const boxes = [
      boxOf(),
      boxOf({
        patientId: '10005',
        patientName: '周建国',
        encounterId: 'enc-2',
        inpatientNo: 'IP-20261225-1005',
        admissionDiagnosisName: '支气管哮喘',
      }),
      boxOf({
        patientId: '10002',
        patientName: null,
        encounterId: 'enc-3',
        inpatientNo: 'IP-20261224-1002',
        admissionDiagnosisName: '2型糖尿病',
      }),
    ]

    expect(filterEmrPatientBoxes(boxes, '')).toEqual(boxes)
    expect(filterEmrPatientBoxes(boxes, '   ')).toEqual(boxes)
    expect(filterEmrPatientBoxes(boxes, '张')).toEqual([boxes[0]])
    expect(filterEmrPatientBoxes(boxes, '建国').map((b) => b.patientId)).toEqual(['10005'])
    expect(filterEmrPatientBoxes(boxes, '10002').map((b) => b.patientId)).toEqual(['10002'])
    expect(filterEmrPatientBoxes(boxes, 'ip-20261225-1005').map((b) => b.patientId)).toEqual(['10005'])
    expect(filterEmrPatientBoxes(boxes, '哮喘').map((b) => b.patientId)).toEqual(['10005'])
    expect(filterEmrPatientBoxes(boxes, '无症状匹配')).toEqual([])
    expect(filterEmrPatientBoxes(boxes, undefined)).toEqual(boxes)
    expect(filterEmrPatientBoxes(boxes, null)).toEqual(boxes)
    // 返回新数组，不修改原入参顺序/内容
    const filtered = filterEmrPatientBoxes(boxes, '张')
    expect(filtered).not.toBe(boxes)
    expect(boxes.map((b) => b.patientId)).toEqual(['10001', '10005', '10002'])
    // 姓名 null 安全
    expect(filterEmrPatientBoxes(boxes, '').some((b) => b.patientName === null)).toBe(true)
  })

  it('EmrWorkbenchView adds patient search input, filters boxes and shows no-match empty state', () => {
    const view = readFileSync(resolve(__dirname, '../views/EmrWorkbenchView.vue'), 'utf8')

    expect(view).toContain('filterEmrPatientBoxes')
    expect(view).toContain('patientKeyword')
    expect(view).toContain('filteredPatients')
    expect(view).toMatch(/v-model(\.trim)?="patientKeyword"/)
    expect(view).toMatch(/placeholder="[^"]*搜索患者/)
    expect(view).toContain('filteredPatients')
    expect(view).toMatch(/v-for="[^"]*box[^"]*filteredPatients/)
    expect(view).toContain('未找到匹配的患者')
    expect(view).toContain('清空搜索')
    // 患者列表加载/刷新/患者盒子/书本能力保留
    expect(view).toContain('timelineStation.loadPatients()')
    expect(view).toContain('timelineStation.refreshSelected')
    expect(view).toContain('emr-patient-box')
    expect(view).toContain('EmrRecordBook')
    expect(view).toContain('selectPatientBox(box)')
  })
})
