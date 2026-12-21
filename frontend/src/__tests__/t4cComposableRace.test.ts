import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import * as aiApi from '../api/ai'
import type { IntentResult, ToolExecutionResult } from '../api/ai'
import * as configApi from '../api/config'
import * as encounterApi from '../api/encounters'
import * as emrApi from '../api/emr'
import type { EmrConflict, EmrEvidence, EmrRecord, EmrVersion } from '../api/emr'
import type { PageResult } from '../api/paging'
import { useAiAssistant } from '../composables/useAiAssistant'
import { useEmrEditor } from '../composables/useEmrEditor'
import { useQualityControl, type QcRow } from '../composables/useQualityControl'
import { useAuthStore } from '../stores/auth'
import { useEmrEditorStore } from '../stores/emrEditor'

vi.mock('vue-router', async () => {
  const actual = await vi.importActual<typeof import('vue-router')>('vue-router')
  return {
    ...actual,
    useRoute: () => ({
      query: {
        category: 'INPATIENT',
        encounterId: '',
        registrationId: '',
        recordId: '',
      },
    }),
    useRouter: () => ({
      push: vi.fn(),
      replace: vi.fn(),
    }),
  }
})

function deferred<T>() {
  let resolve: (value: T) => void = () => undefined
  let reject: (reason?: unknown) => void = () => undefined
  const promise = new Promise<T>((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
}

function record(id: string, status = 'DRAFT'): EmrRecord {
  return {
    recordId: id,
    recordNo: id,
    emrCategory: 'INPATIENT',
    encounterId: 'E1',
    registrationId: null,
    patientId: 'P1',
    recordType: 'ADMISSION',
    title: id,
    recordDate: '2026-12-21',
    recordSeq: 1,
    templateId: 'T1',
    templateVersion: '1',
    authorDoctorId: 'D1',
    departmentId: 'DEP',
    status,
    reviewStage: 'RESIDENT_DRAFT',
    dueRule: null,
    dueAt: null,
    qcStatus: null,
    qcReturnReason: null,
    qcRevisionNotice: status === 'ARCHIVED',
    currentVersionId: `ver-${id}`,
    creationSource: 'MANUAL',
    signedAt: null,
    signedBy: null,
    archivedAt: null,
    version: 1,
    createdAt: '2026-12-21T00:00:00Z',
  }
}

function versionOf(id: string): EmrVersion {
  return {
    versionId: `ver-${id}`,
    recordId: id,
    versionNo: 1,
    sections: [{ code: 'HPI', title: '现病史', content: id }],
    contentHash: 'hash',
    source: 'MANUAL',
    changeReason: null,
    versionStatus: 'DRAFT',
    aiGenerationId: null,
    basedOnVersionId: null,
    createdBy: 'D1',
    createdAt: '2026-12-21T00:00:00Z',
  }
}

function conflictOf(id: string): EmrConflict {
  return {
    conflictId: `c-${id}`,
    recordId: id,
    versionId: `ver-${id}`,
    sectionCode: 'HPI',
    wrongText: id,
    sourceLabel: null,
    actualFact: null,
    suggestedFix: null,
    resolved: false,
    resolvedBy: null,
    resolvedAt: null,
    createdAt: '2026-12-21T00:00:00Z',
  }
}

function evidenceOf(id: string): EmrEvidence {
  return {
    evidenceId: `ev-${id}`,
    versionId: `ver-${id}`,
    sectionCode: 'HPI',
    fieldCode: null,
    sourceType: 'RAG',
    sourceId: null,
    sourceVersion: null,
    excerpt: id,
    confidence: null,
    locator: null,
    ragDocVersion: '2026.1',
    supportStatus: 'DIRECTLY_SUPPORTED',
    reviewStatus: 'PENDING',
  }
}

function page<T>(items: T[]): PageResult<T> {
  return { items, page: 1, size: 50, total: items.length, pages: 1 }
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.restoreAllMocks()
})

describe('emr editor late responses', () => {
  it('drops an openRecord that is still loading versions after another record opens', async () => {
    const versions = deferred<void>()
    vi.spyOn(emrApi, 'fetchEmrRecord').mockImplementation(async (id) => record(id))
    vi.spyOn(emrApi, 'fetchEmrVersions').mockImplementation(async (id) => {
      if (id === 'A') {
        await versions.promise
      }
      return [versionOf(id)]
    })
    vi.spyOn(emrApi, 'fetchEmrConflicts').mockImplementation(async (id) => [conflictOf(id)])
    vi.spyOn(emrApi, 'fetchEmrEvidence').mockImplementation(async (id) => [evidenceOf(id)])
    const editor = useEmrEditor()
    const first = editor.openRecord('A')
    await vi.waitFor(() => expect(emrApi.fetchEmrVersions).toHaveBeenCalledWith('A'))
    expect(editor.store.current).toBeNull()
    const second = editor.openRecord('B')
    await second
    versions.resolve()
    await first
    expect(editor.store.current?.recordId).toBe('B')
    expect(editor.store.versions.map((item) => item.recordId)).toEqual(['B'])
    expect(editor.store.conflicts.map((item) => item.recordId)).toEqual(['B'])
    expect(editor.store.evidence.map((item) => item.excerpt)).toEqual(['B'])
  })

  it('drops an openRecord that is still loading evidence after the track changes', async () => {
    const evidence = deferred<void>()
    vi.spyOn(emrApi, 'fetchEmrRecord').mockImplementation(async (id) => record(id))
    vi.spyOn(emrApi, 'fetchEmrVersions').mockImplementation(async (id) => [versionOf(id)])
    vi.spyOn(emrApi, 'fetchEmrConflicts').mockImplementation(async (id) => [conflictOf(id)])
    vi.spyOn(emrApi, 'fetchEmrEvidence').mockImplementation(async (id) => {
      if (id === 'A') {
        await evidence.promise
      }
      return [evidenceOf(id)]
    })
    const editor = useEmrEditor()
    const first = editor.openRecord('A')
    await vi.waitFor(() => expect(emrApi.fetchEmrEvidence).toHaveBeenCalledWith('A', 1))
    expect(editor.store.current).toBeNull()
    editor.invalidateLoads()
    editor.store.setCategory('OUTPATIENT')
    evidence.resolve()
    await first
    expect(editor.store.current).toBeNull()
    expect(editor.store.category).toBe('OUTPATIENT')
    expect(editor.store.versions).toEqual([])
    expect(editor.store.conflicts).toEqual([])
    expect(editor.store.evidence).toEqual([])
  })

  it('does not apply a late saveDraft over a record the user already left', async () => {
    useAuthStore().setSession({ userId: '2001', username: 'attending', roles: ['ATTENDING'], token: 'tok' })
    const editor = useEmrEditor()
    editor.store.current = record('A')
    editor.store.versions = [versionOf('A')]
    editor.store.sections = [{ code: 'HPI', title: '现病史', content: 'A' }]
    const saved = deferred<EmrRecord>()
    vi.spyOn(emrApi, 'saveEmrDraft').mockReturnValue(saved.promise)
    const fetchRecord = vi.spyOn(emrApi, 'fetchEmrRecord')
    const pending = editor.saveDraft()
    await vi.waitFor(() => expect(emrApi.saveEmrDraft).toHaveBeenCalled())
    editor.invalidateLoads()
    editor.store.current = record('B')
    editor.store.versions = [versionOf('B')]
    saved.resolve(record('A', 'DRAFT'))
    await pending
    expect(editor.store.current?.recordId).toBe('B')
    expect(fetchRecord).not.toHaveBeenCalled()
  })

  it('does not reopen a created record when the list request is abandoned by a track switch', async () => {
    const editor = useEmrEditor()
    editor.store.encounterId = 'E1'
    const created = record('NEW')
    vi.spyOn(emrApi, 'createInpatientRecord').mockResolvedValue(created)
    const list = deferred<PageResult<EmrRecord>>()
    vi.spyOn(emrApi, 'fetchInpatientRecords').mockReturnValue(list.promise)
    const fetchRecord = vi.spyOn(emrApi, 'fetchEmrRecord')
    const pending = editor.createRecord({
      templateId: 'T1',
      recordType: 'ADMISSION',
      title: '新建',
      recordDate: '2026-12-21',
    })
    await vi.waitFor(() => expect(emrApi.fetchInpatientRecords).toHaveBeenCalledWith('E1'))
    editor.invalidateLoads()
    editor.store.setCategory('OUTPATIENT')
    list.resolve(page([created]))
    await pending
    expect(editor.store.category).toBe('OUTPATIENT')
    expect(editor.store.current).toBeNull()
    expect(editor.store.versions).toEqual([])
    expect(editor.store.evidence).toEqual([])
    expect(fetchRecord).not.toHaveBeenCalled()
  })

  it('does not write errorMessage when a stale save fails', async () => {
    useAuthStore().setSession({ userId: '2001', username: 'attending', roles: ['ATTENDING'], token: 'tok' })
    const editor = useEmrEditor()
    editor.store.current = record('A')
    editor.store.versions = [versionOf('A')]
    const failed = deferred<EmrRecord>()
    vi.spyOn(emrApi, 'saveEmrDraft').mockReturnValue(failed.promise)
    const pending = editor.saveDraft()
    await vi.waitFor(() => expect(emrApi.saveEmrDraft).toHaveBeenCalled())
    editor.invalidateLoads()
    editor.store.current = record('B')
    failed.reject(new Error('旧保存失败'))
    await pending
    expect(editor.store.errorMessage).toBe('')
    expect(editor.store.current?.recordId).toBe('B')
  })

  it('clears the archive binding when the open record changes and ignores the late token', async () => {
    const editor = useEmrEditor()
    editor.store.encounterId = 'E1'
    editor.store.current = record('A', 'SIGNED')
    const late = deferred<ToolExecutionResult>()
    const propose = vi.spyOn(aiApi, 'proposeEmrArchiveTool')
    propose.mockResolvedValueOnce({
      toolName: 'propose_emr_archive',
      status: 'CONFIRMATION_REQUIRED',
      result: null,
      requiresConfirmation: true,
      confirmationId: 'c-a',
      toolCallId: 't-a',
      message: null,
    })
    await editor.proposeArchive('PDF')
    expect(editor.confirmationId.value).toBe('c-a')
    propose.mockReturnValueOnce(late.promise)
    const pending = editor.proposeArchive('PDF')
    await vi.waitFor(() => expect(propose).toHaveBeenCalledTimes(2))
    vi.spyOn(emrApi, 'fetchEmrRecord').mockImplementation(async (id) => record(id, 'SIGNED'))
    vi.spyOn(emrApi, 'fetchEmrVersions').mockImplementation(async (id) => [versionOf(id)])
    vi.spyOn(emrApi, 'fetchEmrConflicts').mockResolvedValue([])
    vi.spyOn(emrApi, 'fetchEmrEvidence').mockResolvedValue([])
    await editor.openRecord('B')
    expect(editor.store.current?.recordId).toBe('B')
    expect(editor.confirmationId.value).toBe('')
    expect(editor.boundArchiveType.value).toBe('')
    expect(editor.toolCallId.value).toBe('')
    late.resolve({
      toolName: 'propose_emr_archive',
      status: 'CONFIRMATION_REQUIRED',
      result: null,
      requiresConfirmation: true,
      confirmationId: 'c-old',
      toolCallId: 't-old',
      message: null,
    })
    await pending
    expect(editor.confirmationId.value).toBe('')
    expect(editor.boundArchiveType.value).toBe('')
    expect(editor.toolCallId.value).toBe('')
  })
})

describe('quality return notice and track cleanup', () => {
  it('keeps the superseded notice after returnRecord reloads', async () => {
    vi.spyOn(configApi, 'fetchWards').mockResolvedValue([{
      wardId: 'W1',
      wardCode: 'W1',
      wardName: '一病区',
      departmentId: 'D1',
      genderPolicy: 'ANY',
      isolationSupported: false,
      status: 'ACTIVE',
    }])
    vi.spyOn(encounterApi, 'fetchEncounters').mockResolvedValue(page([{
      encounterId: 'E1',
      inpatientNo: 'IP1',
      applicationId: 'A1',
      patientId: 'P1',
      status: 'IN_HOSPITAL',
      admittingDepartmentId: 'D1',
      wardId: 'W1',
      admissionType: 'ELECTIVE',
      version: 1,
      createdAt: '2026-12-21T00:00:00Z',
    }]))
    vi.spyOn(emrApi, 'fetchInpatientRecords').mockResolvedValue(page([record('R1', 'SIGNED')]))
    vi.spyOn(emrApi, 'fetchEmrConflicts').mockResolvedValue([])
    vi.spyOn(emrApi, 'qcReturnEmr').mockResolvedValue({ ...record('R1', 'RETURNED_QC'), qcRevisionNotice: true })
    const qc = useQualityControl()
    const row: QcRow = {
      encounterId: 'E1',
      inpatientNo: 'IP1',
      patientId: 'P1',
      wardId: 'W1',
      recordId: 'R1',
      recordNo: 'R1',
      recordType: 'ADMISSION',
      title: 'R1',
      status: 'SIGNED',
      unresolvedConflicts: 0,
      version: 1,
      qcRevisionNotice: false,
    }
    const updated = await qc.returnRecord(row, '诊断依据不足')
    expect(updated?.qcRevisionNotice).toBe(true)
    expect(qc.notice.value).toContain('SUPERSEDED')
    expect(qc.notice.value).toContain('qcRevisionNotice')
  })

  it('clears an outpatient patientId when adopting the inpatient track', () => {
    const store = useEmrEditorStore()
    store.patientId = 'P-OUT'
    store.registrationId = 'REG-1'
    store.category = 'OUTPATIENT'
    store.adoptTrack('INPATIENT')
    expect(store.category).toBe('INPATIENT')
    expect(store.patientId).toBe('')
    expect(store.registrationId).toBe('')
  })
})

describe('ai assistant record switch', () => {
  it('ignores a late parse after the current record changes inside the same encounter', async () => {
    const emr = useEmrEditorStore()
    emr.category = 'INPATIENT'
    emr.encounterId = 'E1'
    emr.current = record('R1')
    const assistant = useAiAssistant()
    const parsed = deferred<IntentResult>()
    vi.spyOn(aiApi, 'parseIntent').mockReturnValue(parsed.promise)
    const pending = assistant.parse('开具检查')
    await vi.waitFor(() => expect(aiApi.parseIntent).toHaveBeenCalledWith('E1', '开具检查', 'R1', expect.any(String)))
    emr.current = record('R2')
    parsed.resolve({
      intentId: 'I1',
      encounterId: 'E1',
      status: 'PARSED',
      actions: [],
      expiresAt: '2026-12-22T00:00:00Z',
      createdAt: '2026-12-21T00:00:00Z',
      version: 0,
    })
    await pending
    expect(assistant.assistant.intent).toBeNull()
  })
})
