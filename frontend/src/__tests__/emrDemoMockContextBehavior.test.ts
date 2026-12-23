import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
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

describe('EMR demo mock context behavior', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
  })

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('loads in-hospital encounters and prefers IP-DEMO-001, falling back to the first encounter', async () => {
    const spy = vi.spyOn(encounterApi, 'fetchEncounters')
      .mockResolvedValueOnce(pageOf([
        encounterOf({ encounterId: 'enc-other', inpatientNo: 'IP-OTHER', patientId: '10009' }),
        encounterOf({ encounterId: 'enc-demo-1', inpatientNo: 'IP-DEMO-001', patientId: '10001' }),
      ]))
      .mockResolvedValueOnce(pageOf([
        encounterOf({ encounterId: 'enc-first', inpatientNo: 'IP-FIRST', patientId: '10008' }),
      ]))

    const editor = useEmrEditor()
    editor.store.setCategory('INPATIENT')
    editor.store.encounterId = ''

    await expect(editor.ensureEncounterContext()).resolves.toBeUndefined()
    expect(spy).toHaveBeenNthCalledWith(1, { status: 'IN_HOSPITAL', page: 1, size: 50 })
    expect(editor.store.encounterId).toBe('enc-demo-1')

    editor.store.encounterId = ''
    await editor.ensureEncounterContext()
    expect(spy).toHaveBeenNthCalledWith(2, { status: 'IN_HOSPITAL', page: 1, size: 50 })
    expect(editor.store.encounterId).toBe('enc-first')
  })

  it('skips when context exists or track is outpatient, and keeps encounter empty on failure or empty list', async () => {
    const spy = vi.spyOn(encounterApi, 'fetchEncounters')

    const editor = useEmrEditor()
    editor.store.setCategory('INPATIENT')
    editor.store.encounterId = 'enc-existing'
    await editor.ensureEncounterContext()
    expect(editor.store.encounterId).toBe('enc-existing')
    expect(spy).not.toHaveBeenCalled()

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

    editor.store.encounterId = ''
    spy.mockResolvedValueOnce(pageOf([]))
    await editor.ensureEncounterContext()
    expect(editor.store.encounterId).toBe('')
  })

  it('mount order is loadTemplates then ensureEncounterContext then loadRecords and existing EMR capabilities stay intact', () => {
    const view = readFileSync(resolve(__dirname, '../views/EmrWorkbenchView.vue'), 'utf8')
    const composable = readFileSync(resolve(__dirname, '../composables/useEmrEditor.ts'), 'utf8')

    const templatesAt = view.indexOf('await editor.loadTemplates()')
    const ensureAt = view.indexOf('await editor.ensureEncounterContext()')
    const recordsAt = view.indexOf('await editor.loadRecords()')
    expect(templatesAt).toBeGreaterThanOrEqual(0)
    expect(ensureAt).toBeGreaterThan(templatesAt)
    expect(recordsAt).toBeGreaterThan(ensureAt)

    expect(view).toContain('const { canEditEmr, canUseAiAssistant } = useRolePermissions()')
    expect(view).toContain('v-if="canEditEmr"')
    expect(view).toContain('v-if="canUseAiAssistant"')
    expect(view).toContain('editor.createRecord')
    expect(view).toContain('editor.saveDraft()')
    expect(view).toContain('editor.validateCurrent()')
    expect(view).toContain('editor.submitReview()')
    expect(view).toContain('editor.sign(attestation)')
    expect(view).toContain('editor.amend(')
    expect(view).toContain('editor.confirmArchive()')
    expect(view).toContain('editor.exportCurrent(')
    expect(view).toContain('版本与差异')
    expect(view).toContain('证据')
    expect(view).toContain('冲突')
    expect(view).not.toContain('AI 调取历史病历填写')
    expect(view.includes("from '@/api") || view.includes('from "@/api')).toBe(false)

    expect(composable).toContain("import { fetchEncounters } from '../api/encounters'")
    expect(composable).toContain('ensureEncounterContext')
    expect(composable).toContain("status: 'IN_HOSPITAL'")
    expect(composable).toContain('IP-DEMO-001')
  })
})
