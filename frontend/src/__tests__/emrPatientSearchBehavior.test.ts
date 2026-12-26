import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import type { EmrPatientBox } from '../api/emr'
import { filterEmrPatientBoxes } from '../components/emr/emrPatientTimeline'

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

function viewSource(): string {
  return readFileSync(resolve(__dirname, '../views/EmrWorkbenchView.vue'), 'utf8')
    .replace(/\r\n/g, '\n')
}

describe('EMR patient search behavior', () => {
  it('filters by name/id/inpatientNo/diagnosis case-insensitively and safely returns new arrays', () => {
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

    for (const emptyKeyword of ['', '   ', null, undefined]) {
      const all = filterEmrPatientBoxes(boxes, emptyKeyword)
      expect(all).toEqual(boxes)
      expect(all).not.toBe(boxes)
      expect(all.map((row) => row.patientId)).toEqual(['10001', '10005', '10002'])
    }

    expect(filterEmrPatientBoxes(boxes, '张').map((row) => row.patientId)).toEqual(['10001'])
    expect(filterEmrPatientBoxes(boxes, ' 建国 ').map((row) => row.patientId)).toEqual(['10005'])
    expect(filterEmrPatientBoxes(boxes, '10002').map((row) => row.patientId)).toEqual(['10002'])
    expect(filterEmrPatientBoxes(boxes, 'ip-20261225-1005').map((row) => row.patientId)).toEqual(['10005'])
    expect(filterEmrPatientBoxes(boxes, 'IP-20261224-1002').map((row) => row.patientId)).toEqual(['10002'])
    expect(filterEmrPatientBoxes(boxes, '哮喘').map((row) => row.patientId)).toEqual(['10005'])
    expect(filterEmrPatientBoxes(boxes, '糖尿病').map((row) => row.patientId)).toEqual(['10002'])
    expect(filterEmrPatientBoxes(boxes, '无症状匹配')).toEqual([])

    const filtered = filterEmrPatientBoxes(boxes, '张')
    expect(filtered).not.toBe(boxes)
    expect(filtered[0]).toBe(boxes[0])
    expect(boxes.map((row) => row.patientId)).toEqual(['10001', '10005', '10002'])
  })

  it('EmrWorkbenchView renders a patient search input, filtered boxes and distinct empty states', () => {
    const view = viewSource()

    expect(view).toContain('filterEmrPatientBoxes')
    expect(view).toContain("const patientKeyword = ref('')")
    expect(view).toContain('const filteredPatients = computed')
    expect(view).toMatch(/v-model\.trim="patientKeyword"/)
    expect(view).toContain('clearable')
    expect(view).toContain('placeholder="搜索患者姓名 / 患者编号 / 住院号 / 诊断"')
    expect(view).toContain('{{ filteredPatients.length }} / {{ timelineStation.patients.value.length }}')
    expect(view).toContain('v-for="box in filteredPatients"')
    expect(view).toContain('未找到匹配的患者')
    expect(view).toContain('清空搜索')
    expect(view).toContain("patientKeyword = ''")
    expect(view).toContain('patientKeyword.trim() && filteredPatients.length === 0')

    const rawEmptyAt = view.indexOf('v-else-if="!timelineStation.patients.value.length"')
    const searchEmptyAt = view.indexOf('patientKeyword.trim() && filteredPatients.length === 0')
    expect(rawEmptyAt).toBeGreaterThanOrEqual(0)
    expect(searchEmptyAt).toBeGreaterThan(rawEmptyAt)
    expect(view).toContain('当前暂无在管患者')
    expect(view).toContain('class="patient-search-input"')
    expect(view).toContain('class="patient-search-count"')

    expect(view).toContain('filterEmrPatientBoxes(\n  timelineStation.patients.value,\n  patientKeyword.value,\n)')
    expect(view).toContain('patient-search-empty')
  })

  it('keeps selection, refresh, book, create dialog, on-demand editor and route-query loading wired while filtering', () => {
    const view = viewSource()

    expect(view).toContain('@click="selectPatientBox(box)"')
    expect(view).toContain('@click="timelineStation.loadPatients()"')
    expect(view).toContain('@click="refreshBook"')
    expect(view).toContain('刷新病历书')
    expect(view).toContain('timelineStation.refreshSelected()')
    expect(view).toContain('@click="openCreateDialog"')
    expect(view).toContain('v-model="createDialogOpen"')
    expect(view).toContain('EmrRecordBook')
    expect(view).toContain(':pages="bookPages"')
    expect(view).toContain('v-if="editor.store.current"')
    expect(view).toContain('editor.saveDraft()')
    expect(view).toContain('editor.sign(attestation)')
    expect(view).toContain('editor.confirmArchive()')

    const mountStart = view.indexOf('onMounted(async () => {')
    const mountEnd = view.indexOf('\n})', mountStart)
    const mountBlock = view.slice(mountStart, mountEnd)
    expect(mountBlock).toContain('await editor.loadTemplates()')
    expect(mountBlock).toContain('if (editor.store.encounterId || editor.store.registrationId)')
    expect(mountBlock).toContain('await editor.loadRecords()')
    expect(mountBlock).toContain('await timelineStation.loadPatients()')
    expect(mountBlock.indexOf('await editor.loadRecords()'))
      .toBeLessThan(mountBlock.indexOf('await timelineStation.loadPatients()'))

    const selectStart = view.indexOf('async function selectPatientBox')
    const selectEnd = view.indexOf('function timelineRecordTrack', selectStart)
    expect(selectStart).toBeGreaterThanOrEqual(0)
    expect(selectEnd).toBeGreaterThan(selectStart)
    const selectBlock = view.slice(selectStart, selectEnd)
    expect(selectBlock).not.toContain('patientKeyword')
    expect(selectBlock).not.toContain('patients.value =')
    expect(selectBlock).toContain('timelineStation.selectPatient(box)')

    expect(view).not.toContain('AI 调取历史病历填写')
    expect(view).not.toContain('storageUri')
    expect(view).not.toContain("baseURL: ''")
    expect(view.includes("from '@/api") || view.includes('from "@/api')).toBe(false)
  })
})
