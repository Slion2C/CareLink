import { beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { createPinia, setActivePinia } from 'pinia'
import * as encounterApi from '../api/encounters'
import type { Encounter } from '../api/encounters'
import type { PageResult } from '../api/paging'
import { useEmrEditor } from '../composables/useEmrEditor'

vi.mock('vue-router', () => ({
  useRoute: () => ({ query: {} }),
  useRouter: () => ({ push: vi.fn() }),
}))

/**
 * AGY 电子病历页本地演示 mock 病历自动加载契约测试：
 * 住院轨道未指定 encounterId 时自动加载在院患者并优先选中演示住院 IP-DEMO-001；
 * 不覆盖已有 encounterId、门诊轨道不触发；页面挂载先确保上下文再加载病历。
 * 严禁编码实现方删改断言。
 */

function encounterOf(overrides: Partial<Encounter> = {}): Encounter {
  return {
    encounterId: 'enc-demo-1',
    inpatientNo: 'IP-DEMO-001',
    applicationId: 'app-1',
    patientId: '10001',
    status: 'IN_HOSPITAL',
    admittingDepartmentId: '1001',
    wardId: 'W01',
    roomId: null,
    bedId: null,
    attendingDoctorId: '3001',
    residentDoctorId: null,
    primaryNurseId: null,
    careLevelId: null,
    insuranceType: null,
    severity: null,
    admissionType: 'ELECTIVE',
    admissionDiagnosisCode: null,
    admissionDiagnosisName: '社区获得性肺炎',
    admissionTime: '2026-12-22T02:00:00Z',
    expectedDischargeDate: null,
    dischargeTime: null,
    replacedByEncounterId: null,
    reissueReason: null,
    version: 0,
    createdAt: '2026-12-22T02:00:00Z',
    sourceRegistrationId: null,
    ...overrides,
  }
}

function pageOf(items: Encounter[]): PageResult<Encounter> {
  return { items, page: 1, size: 50, total: items.length, pages: 1 }
}

describe('EMR Demo Mock Context Contract', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
  })

  it('ensureEncounterContext auto-selects demo inpatient encounter when empty and prefers IP-DEMO-001', async () => {
    const spy = vi.spyOn(encounterApi, 'fetchEncounters').mockResolvedValue(pageOf([
      encounterOf({ encounterId: 'enc-other', inpatientNo: 'IP-OTHER', patientId: '10009' }),
      encounterOf(),
    ]))
    const editor = useEmrEditor()
    editor.store.setCategory('INPATIENT')
    editor.store.encounterId = ''
    expect(typeof editor.ensureEncounterContext).toBe('function')

    await editor.ensureEncounterContext()

    expect(spy).toHaveBeenCalledWith({ status: 'IN_HOSPITAL', page: 1, size: 50 })
    expect(editor.store.encounterId).toBe('enc-demo-1')
  })

  it('ensureEncounterContext falls back to first inpatient encounter and does not override existing context', async () => {
    const spy = vi.spyOn(encounterApi, 'fetchEncounters').mockResolvedValue(pageOf([
      encounterOf({ encounterId: 'enc-first', inpatientNo: 'IP-FIRST', patientId: '10008' }),
    ]))
    const editor = useEmrEditor()
    editor.store.setCategory('INPATIENT')
    editor.store.encounterId = ''
    await editor.ensureEncounterContext()
    expect(editor.store.encounterId).toBe('enc-first')

    editor.store.encounterId = 'enc-existing'
    spy.mockClear()
    await editor.ensureEncounterContext()
    expect(editor.store.encounterId).toBe('enc-existing')
    expect(spy).not.toHaveBeenCalled()
  })

  it('ensureEncounterContext skips outpatient track and tolerates fetch failure', async () => {
    const spy = vi.spyOn(encounterApi, 'fetchEncounters').mockResolvedValue(pageOf([encounterOf()]))
    const editor = useEmrEditor()
    editor.store.setCategory('OUTPATIENT')
    editor.store.registrationId = '60001'
    await editor.ensureEncounterContext()
    expect(spy).not.toHaveBeenCalled()
    expect(editor.store.encounterId).toBe('')

    editor.store.adoptTrack('INPATIENT')
    editor.store.encounterId = ''
    spy.mockRejectedValueOnce(new Error('住院列表暂不可用'))
    await expect(editor.ensureEncounterContext()).resolves.toBeUndefined()
    expect(editor.store.encounterId).toBe('')
  })

  it('EmrWorkbenchView ensures encounter context before loading records and keeps existing EMR capabilities', () => {
    const view = readFileSync(resolve(__dirname, '../views/EmrWorkbenchView.vue'), 'utf8')
    const composable = readFileSync(resolve(__dirname, '../composables/useEmrEditor.ts'), 'utf8')

    expect(view).toContain('ensureEncounterContext')
    expect(view.indexOf('ensureEncounterContext')).toBeLessThan(view.indexOf('editor.loadRecords()'))
    expect(view).toContain('editor.loadTemplates()')
    expect(view).toContain('editor.loadRecords()')
    expect(view).toContain('editor.createRecord')
    expect(view).toContain('editor.saveDraft()')
    expect(view).toContain('editor.sign(attestation)')
    expect(view).toContain('editor.confirmArchive()')
    expect(view).not.toContain('AI 调取历史病历填写')
    expect(view.includes("from '@/api") || view.includes('from "@/api')).toBe(false)

    expect(composable).toContain('ensureEncounterContext')
    expect(composable).toContain('fetchEncounters')
    expect(composable).toContain("status: 'IN_HOSPITAL'")
    expect(composable).toContain('IP-DEMO-001')
  })
})
