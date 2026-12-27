import { readFileSync } from 'node:fs'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { isConsultationReadonly, templatesForConsultationTrack, validateConsultationForAi } from '../composables/useConsultations'
import {
  archiveTokenAligned,
  emrActionVisibility,
  emrAuthorActionsVisible,
  evidenceDegraded,
  evidenceVersionTag,
  mountAndClickDownload,
  type DownloadHost,
} from '../composables/useEmrEditor'
import {
  asyncScopeAllows,
  bindArchiveToken,
  clearArchiveBinding,
  commitIfCurrent,
  createAsyncScope,
  disposeAsyncScope,
  emptyArchiveBinding,
  nextAsyncToken,
  polledEmrLocation,
} from '../composables/clinicalAsync'
import { rolePermissions } from '../composables/useRolePermissions'
import { applyAuthGuards, routes } from '../router'
import { useAuthStore } from '../stores/auth'
import { useEmrEditorStore } from '../stores/emrEditor'
import { emptyWriteKey, resetWriteKey, stableWriteKey } from '../utils/stableWriteKey'
import type { EmrRecord } from '../api/emr'

function record(status: string, category = 'INPATIENT'): EmrRecord {
  return {
    recordId: '1',
    recordNo: 'EMR1',
    emrCategory: category,
    encounterId: category === 'OUTPATIENT' ? null : '9',
    registrationId: category === 'OUTPATIENT' ? '8' : null,
    patientId: '10001',
    recordType: 'ADMISSION',
    title: '入院记录',
    recordDate: '2026-12-21',
    recordSeq: 1,
    templateId: '3',
    templateVersion: '1',
    authorDoctorId: '3001',
    departmentId: '1001',
    status,
    reviewStage: 'RESIDENT_DRAFT',
    dueRule: null,
    dueAt: null,
    qcStatus: null,
    qcReturnReason: null,
    qcRevisionNotice: false,
    currentVersionId: '4',
    creationSource: 'MANUAL',
    signedAt: null,
    signedBy: null,
    archivedAt: null,
    version: 1,
    createdAt: '2026-12-21T00:00:00Z',
  }
}

describe('consultation and emr gates', () => {
  it('lists missing consultation fields in clinical order', () => {
    expect(validateConsultationForAi({
      chiefComplaint: '',
      presentIllness: '有',
      pastHistory: ' ',
      physicalExam: '',
      initialDiagnosis: '待查',
      note: '',
    })).toEqual(['主诉', '既往史'])
    expect(isConsultationReadonly('RECORD_GENERATED')).toBe(false)
    expect(isConsultationReadonly('RECORD_SIGNED')).toBe(true)
  })

  it('treats returned QC drafts as editable and blocks empty evidence', () => {
    const resident = rolePermissions(['RESIDENT'])
    const returned = emrActionVisibility(resident, record('RETURNED_QC'), 0)
    expect(returned.canSaveDraft).toBe(true)
    expect(returned.canSign).toBe(false)
    expect(returned.canArchive).toBe(false)
    expect(evidenceDegraded([])).toBe(true)
    expect(evidenceDegraded([{ supportStatus: 'MISSING', ragDocVersion: '2026.1' }])).toBe(true)
    expect(evidenceDegraded([{ supportStatus: 'DIRECTLY_SUPPORTED', ragDocVersion: '2026.1' }])).toBe(false)
    expect(evidenceDegraded([
      { sourceType: 'DOCTOR_INPUT', supportStatus: 'DIRECTLY_SUPPORTED', ragDocVersion: null },
      { sourceType: 'EXAM_REPORT', supportStatus: 'DIRECTLY_SUPPORTED', ragDocVersion: null },
      { sourceType: 'ORDER', supportStatus: 'DIRECTLY_SUPPORTED', ragDocVersion: null },
    ])).toBe(false)
    expect(evidenceDegraded([
      { sourceType: 'AI_INFERENCE', supportStatus: 'DIRECTLY_SUPPORTED', ragDocVersion: null },
    ])).toBe(true)
    expect(evidenceVersionTag({ sourceType: 'EXAM_REPORT', ragDocVersion: null }))
      .toEqual({ label: '本院实时记录', tone: 'info' })
    expect(evidenceVersionTag({ sourceType: 'AI_INFERENCE', ragDocVersion: null }))
      .toEqual({ label: '未锁定', tone: 'warning' })
    expect(evidenceVersionTag({ sourceType: 'AI_INFERENCE', ragDocVersion: '2026.1' }))
      .toEqual({ label: '2026.1', tone: 'success' })
  })

  it('allows PENDING_SIGN to be signed and blocks draft writes and archive', () => {
    const attending = rolePermissions(['ATTENDING'])
    const pending = emrActionVisibility(attending, record('PENDING_SIGN'), 0)
    expect(pending.canSign).toBe(true)
    expect(pending.canSaveDraft).toBe(false)
    expect(pending.canValidate).toBe(false)
    expect(pending.canSubmitReview).toBe(false)
    expect(pending.canArchive).toBe(false)
    expect(emrActionVisibility(attending, record('PENDING_SIGN'), 2).canSign).toBe(false)
    expect(emrActionVisibility(rolePermissions(['RESIDENT']), record('PENDING_SIGN'), 0).canSign).toBe(false)
    expect(emrActionVisibility(rolePermissions(['RESIDENT']), record('PENDING_SIGN', 'OUTPATIENT'), 0).canSign).toBe(true)
    expect(emrActionVisibility(attending, record('DRAFT'), 0).canSaveDraft).toBe(true)
  })

  it('hides create and AI actions for nurse, head nurse and QC officer', () => {
    expect(emrAuthorActionsVisible(rolePermissions(['NURSE']))).toEqual({ create: false, ai: false })
    expect(emrAuthorActionsVisible(rolePermissions(['HEAD_NURSE']))).toEqual({ create: false, ai: false })
    expect(emrAuthorActionsVisible(rolePermissions(['QC_OFFICER']))).toEqual({ create: false, ai: false })
    expect(emrAuthorActionsVisible(rolePermissions(['RESIDENT']))).toEqual({ create: true, ai: true })
    const source = readFileSync(new URL('../views/EmrWorkbenchView.vue', import.meta.url), 'utf8')
    expect(source).toContain('const { canEditEmr, canUseAiAssistant } = useRolePermissions()')
    expect(source).toContain('v-if="canEditEmr"')
    expect(source).toContain('v-if="canUseAiAssistant"')
  })

  it('drops a stale archive token when the format changes and binds only the new one', () => {
    let state = clearArchiveBinding(emptyArchiveBinding(), 'PDF')
    expect(archiveTokenAligned(state.boundType, state.archiveType, state.confirmationId)).toBe(false)
    state = bindArchiveToken(state, 'PDF', 'confirm-pdf', 'tool-pdf')
    expect(archiveTokenAligned(state.boundType, state.archiveType, state.confirmationId)).toBe(true)
    state = clearArchiveBinding(state, 'JSON')
    expect(state.confirmationId).toBe('')
    expect(state.toolCallId).toBe('')
    expect(archiveTokenAligned(state.boundType, state.archiveType, state.confirmationId)).toBe(false)
    state = bindArchiveToken(state, 'PDF', 'confirm-pdf', 'tool-pdf')
    expect(state.confirmationId).toBe('')
    state = bindArchiveToken(state, 'JSON', 'confirm-json', 'tool-json')
    expect(state.archiveType).toBe('JSON')
    expect(state.boundType).toBe('JSON')
    expect(archiveTokenAligned(state.boundType, state.archiveType, state.confirmationId)).toBe(true)
  })

  it('reuses one idempotency key after failure and rotates it after success', () => {
    const bag = emptyWriteKey()
    const payload = { recordId: '1', version: 0 }
    const first = stableWriteKey(bag, payload)
    const reused = stableWriteKey(bag, payload)
    expect(reused).toBe(first)
    expect(first.length).toBeGreaterThan(0)
    expect(first.length).toBeLessThanOrEqual(64)
    resetWriteKey(bag)
    const rotated = stableWriteKey(bag, payload)
    expect(rotated).not.toBe(first)
  })

  it('removes the download link before revoking the blob url', () => {
    vi.useFakeTimers()
    const events: string[] = []
    const host: DownloadHost = {
      createElement: () => ({
        href: '',
        download: '',
        click: () => events.push('click'),
        remove: () => events.push('remove'),
      }),
      body: {
        appendChild: () => events.push('append'),
        removeChild: () => events.push('detach'),
      },
    }
    const revoked: string[] = []
    mountAndClickDownload(host, 'blob:emr', 'note.pdf', (url) => revoked.push(url))
    expect(events).toEqual(['append', 'click', 'remove'])
    expect(revoked).toEqual([])
    vi.runAllTimers()
    expect(revoked).toEqual(['blob:emr'])
  })

  it('clears the other track when the category or record context changes', () => {
    setActivePinia(createPinia())
    const store = useEmrEditorStore()
    store.encounterId = 'E1'
    store.patientId = 'P1'
    store.registrationId = 'R-STALE'
    store.setCategory('OUTPATIENT')
    expect(store.category).toBe('OUTPATIENT')
    expect(store.encounterId).toBe('')
    expect(store.patientId).toBe('')
    expect(store.records).toEqual([])
    store.encounterId = 'E-LEAK'
    store.adoptTrack('OUTPATIENT')
    expect(store.encounterId).toBe('')
    store.registrationId = 'R1'
    store.setCategory('INPATIENT')
    expect(store.registrationId).toBe('')
    expect(store.encounterId).toBe('')
    expect(store.patientId).toBe('')
  })

  it('filters consultation templates by inpatient and outpatient record types', () => {
    const templates = [
      { code: 'ADM', recordType: 'ADMISSION' },
      { code: 'INI', recordType: 'OUTPATIENT_INITIAL' },
      { code: 'FOL', recordType: 'OUTPATIENT_FOLLOWUP' },
      { code: 'EM', recordType: 'EMERGENCY_NOTE' },
    ]
    expect(templatesForConsultationTrack(templates, 'OUTPATIENT').map((item) => item.code)).toEqual(['INI', 'FOL', 'EM'])
    expect(templatesForConsultationTrack(templates, 'INPATIENT').map((item) => item.code)).toEqual(['ADM'])
  })

  it('does not navigate after the poll token is dropped or the page is unmounted', () => {
    const scope = createAsyncScope()
    const token = nextAsyncToken(scope)
    const saved = { emrCategory: 'INPATIENT', encounterId: 'E1', registrationId: '', emrRecordId: 'R1' }
    const task = { recordId: 'R9' }
    expect(polledEmrLocation(scope, token, true, saved, task)?.query.recordId).toBe('R9')
    const switched = nextAsyncToken(scope)
    expect(polledEmrLocation(scope, token, true, saved, task)).toBeNull()
    let written = 'kept'
    commitIfCurrent(scope, switched, false, () => {
      written = 'cross'
    })
    expect(written).toBe('kept')
    disposeAsyncScope(scope)
    expect(asyncScopeAllows(scope, switched, true)).toBe(false)
    commitIfCurrent(scope, switched, true, () => {
      written = 'unmounted'
    })
    expect(written).toBe('kept')
  })

  it('sends mixed ADMIN roles away from clinical pages', async () => {
    setActivePinia(createPinia())
    const router = createRouter({ history: createMemoryHistory(), routes })
    applyAuthGuards(router)
    const auth = useAuthStore()
    auth.setSession({ userId: '1', username: 'mix', roles: ['ADMIN', 'RESIDENT'], token: 'tok-mix' })
    await router.push('/consultations')
    expect(router.currentRoute.value.path).toBe('/config')
    await router.push('/emr')
    expect(router.currentRoute.value.path).toBe('/config')
    auth.setSession({ userId: '2', username: 'nurse', roles: ['NURSE'], token: 'tok-nurse' })
    await router.push('/consultations')
    expect(router.currentRoute.value.path).toBe('/')
  })

  it('keeps consultation, emr and AI views off the api module', () => {
    const files = ['../views/ConsultationView.vue', '../views/EmrWorkbenchView.vue', '../components/AiAssistantDrawer.vue']
    for (const file of files) {
      const source = readFileSync(new URL(file, import.meta.url), 'utf8')
      expect(source.includes("from '@/api") || source.includes('from "@/api')).toBe(false)
    }
    const emr = readFileSync(new URL('../composables/useEmrEditor.ts', import.meta.url), 'utf8')
    expect(emr).toContain('route.query.category')
    expect(emr).toContain('route.query.encounterId')
    expect(emr).toContain('route.query.registrationId')
    expect(emr).toContain('route.query.recordId')
    expect(emr).toContain('setTimeout(() => revoke(url), 0)')
  })
})

afterEach(() => {
  vi.useRealTimers()
})
