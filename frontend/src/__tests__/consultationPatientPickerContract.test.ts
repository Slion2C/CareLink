import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import * as encounterApi from '../api/encounters'
import * as emrApi from '../api/emr'
import { useConsultations } from '../composables/useConsultations'
import {
  formatConsultationEncounterOption,
  formatConsultationHistoryTitle,
} from '../components/consultation/useConsultationView'

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: vi.fn(), currentRoute: { value: { query: {} } } }),
}))

const ROOT = resolve(__dirname, '..')

describe('医生问病页患者选择器与既往病历中文标题契约', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
  })

  it('useConsultations.loadLookups 保留患者姓名、患者编号与入院诊断，而非仅保留住院号', async () => {
    vi.spyOn(encounterApi, 'fetchEncounters').mockResolvedValue({
      items: [
        {
          encounterId: '2136804680913657861',
          inpatientNo: 'IP-20261224-1001',
          patientId: '10001',
          patientName: '张心内',
          applicationId: '1',
          status: 'IN_HOSPITAL',
          admittingDepartmentId: '1001',
          admissionType: 'OUTPATIENT',
          admissionDiagnosisName: '社区获得性肺炎',
          version: 1,
          createdAt: '2026-12-24T00:00:00Z',
        },
      ],
      total: 1,
      page: 1,
      size: 50,
      pages: 1,
    })
    vi.spyOn(emrApi, 'fetchEmrTemplates').mockResolvedValue([])

    const station = useConsultations()
    await station.loadLookups()

    expect(station.encounters.value).toHaveLength(1)
    expect(station.encounters.value[0]).toMatchObject({
      encounterId: '2136804680913657861',
      inpatientNo: 'IP-20261224-1001',
      patientId: '10001',
      patientName: '张心内',
      admissionDiagnosisName: '社区获得性肺炎',
    })
  })

  it('患者下拉展示优先显示患者姓名与住院号/诊断，既往记录英文类型码转为中文标题', () => {
    const withDiag = formatConsultationEncounterOption({
      encounterId: '1',
      inpatientNo: 'IP-20261224-1001',
      patientName: '张心内',
      admissionDiagnosisName: '社区获得性肺炎',
    })
    expect(withDiag).toContain('张心内')
    expect(withDiag).toContain('IP-20261224-1001')
    expect(withDiag).toContain('社区获得性肺炎')
    expect(withDiag.indexOf('张心内')).toBeLessThan(withDiag.indexOf('IP-20261224-1001'))

    const fallbackName = formatConsultationEncounterOption({
      encounterId: '2',
      inpatientNo: 'IP-20261224-1002',
      patientName: null,
    })
    expect(fallbackName).toContain('姓名未记录')
    expect(fallbackName).toContain('IP-20261224-1002')

    expect(formatConsultationHistoryTitle({ title: 'DAILY_COURSE', recordType: 'DAILY_COURSE' })).toBe('日常病程记录')
    expect(formatConsultationHistoryTitle({ title: 'FIRST_COURSE', recordType: 'FIRST_COURSE' })).toBe('首次病程记录')
    expect(formatConsultationHistoryTitle({ title: 'ADMISSION', recordType: 'ADMISSION' })).toBe('入院记录')
    expect(formatConsultationHistoryTitle({ title: 'OUTPATIENT_FOLLOWUP', recordType: 'OUTPATIENT_FOLLOWUP' })).toBe('门诊复诊病历')
    expect(formatConsultationHistoryTitle({ title: '危急值处置病程记录', recordType: 'DAILY_COURSE' })).toBe('危急值处置病程记录')
  })

  it('ConsultationView 使用明确患者选择下拉（非裸编号）且支持姓名/住院号搜索与既往中文标题', () => {
    const view = readFileSync(resolve(ROOT, 'views/ConsultationView.vue'), 'utf8')
    expect(view).toContain('选择患者')
    expect(view).toContain('filterable')
    expect(view).toContain('encounterOptionLabel(item)')
    expect(view).toContain('historyRecordTitle(')
    expect(view).not.toContain(':label="item.inpatientNo"')
    expect(view).not.toContain('placeholder="选择住院记录"')
    expect(view).not.toContain("from '@/api")
  })
})
