import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { AxiosError, type AxiosHeaders, type InternalAxiosRequestConfig } from 'axios'
import { routes, applyAuthGuards } from '../router'
import { useAuthStore } from '../stores/auth'
import { rolePermissions } from '../composables/useRolePermissions'
import {
  ApiError,
  apiGetBlob,
  apiInternalPost,
  http,
  resetApiClientForTests,
  setTokenProvider,
} from '../api/client'
import { isConsultationReadonly, validateConsultationForAi } from '../composables/useConsultations'
import { emrActionVisibility } from '../composables/useEmrEditor'
import type { EmrRecord } from '../api/emr'

/**
 * AGY T4C（Issue #11）Wave 4 前端路由、7 角色 RBAC、医生问病门禁、
 * 双轨 EMR 状态机与受控归档/导出底层契约红灯测试（严禁 Grok 删改断言）。
 */

function sampleRecord(overrides: Partial<EmrRecord> = {}): EmrRecord {
  return {
    recordId: '7001',
    recordNo: 'EMR202612210001',
    emrCategory: 'INPATIENT',
    encounterId: '5001',
    registrationId: null,
    patientId: '1001',
    recordType: 'ADMISSION',
    title: '入院记录',
    recordDate: '2026-12-21',
    recordSeq: 1,
    templateId: '3001',
    templateVersion: '1.0',
    authorDoctorId: '2001',
    departmentId: '1001',
    status: 'DRAFT',
    reviewStage: 'RESIDENT_DRAFT',
    dueRule: '24h内完成',
    dueAt: '2026-12-22T00:00:00Z',
    qcStatus: 'PENDING',
    qcReturnReason: null,
    qcRevisionNotice: false,
    currentVersionId: '8001',
    creationSource: 'MANUAL',
    signedAt: null,
    signedBy: null,
    archivedAt: null,
    version: 0,
    createdAt: '2026-12-21T00:00:00Z',
    ...overrides,
  }
}

describe('Wave 4 Consultation, EMR, AI & QC Contract', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  afterEach(() => {
    resetApiClientForTests()
    http.defaults.adapter = undefined
  })

  it('protects /consultations, /emr and /qc routes by auth and role boundaries', async () => {
    const router = createRouter({ history: createMemoryHistory(), routes })
    applyAuthGuards(router)

    await router.push('/consultations')
    await router.isReady()
    expect(router.currentRoute.value.path).toBe('/login')

    await router.push('/emr')
    expect(router.currentRoute.value.path).toBe('/login')

    await router.push('/qc')
    expect(router.currentRoute.value.path).toBe('/login')

    const auth = useAuthStore()
    auth.setSession({ userId: '2011', username: 'resident', roles: ['RESIDENT'], token: 'tok-res' })
    await router.push('/consultations')
    expect(router.currentRoute.value.path).toBe('/consultations')
    await router.push('/emr')
    expect(router.currentRoute.value.path).toBe('/emr')
    await router.push('/qc')
    expect(router.currentRoute.value.path).toBe('/qc')

    // 护士与质控员可进入 /emr 与 /qc（只读/质控），但不可进入医生问病写入页 /consultations
    auth.setSession({ userId: '4011', username: 'nurse', roles: ['NURSE'], token: 'tok-nurse' })
    await router.push('/consultations')
    expect(router.currentRoute.value.path).toBe('/')
    await router.push('/emr')
    expect(router.currentRoute.value.path).toBe('/emr')
    await router.push('/qc')
    expect(router.currentRoute.value.path).toBe('/qc')

    auth.setSession({ userId: '5011', username: 'qc', roles: ['QC_OFFICER'], token: 'tok-qc' })
    await router.push('/consultations')
    expect(router.currentRoute.value.path).toBe('/')
    await router.push('/qc')
    expect(router.currentRoute.value.path).toBe('/qc')

    // ADMIN 严禁进入临床页，回落 /config
    auth.setSession({ userId: '9001', username: 'admin', roles: ['ADMIN'], token: 'tok-admin' })
    await router.push('/consultations')
    expect(router.currentRoute.value.path).toBe('/config')
    await router.push('/emr')
    expect(router.currentRoute.value.path).toBe('/config')
    await router.push('/qc')
    expect(router.currentRoute.value.path).toBe('/config')
  })

  it('enforces 7-role RBAC flags for consultations, dual-track EMR sign/archive, AI and QC return', () => {
    const resident = rolePermissions(['RESIDENT'])
    expect(resident.canManageConsultations).toBe(true)
    expect(resident.canEditEmr).toBe(true)
    expect(resident.canSignOutpatientEmr).toBe(true)
    expect(resident.canSignInpatientEmr).toBe(false)
    expect(resident.canArchiveOutpatientEmr).toBe(true)
    expect(resident.canArchiveInpatientEmr).toBe(false)
    expect(resident.canUseAiAssistant).toBe(true)
    expect(resident.canQcReturnEmr).toBe(false)

    const attending = rolePermissions(['ATTENDING'])
    expect(attending.canManageConsultations).toBe(true)
    expect(attending.canEditEmr).toBe(true)
    expect(attending.canSignOutpatientEmr).toBe(true)
    expect(attending.canSignInpatientEmr).toBe(true)
    expect(attending.canArchiveOutpatientEmr).toBe(true)
    expect(attending.canArchiveInpatientEmr).toBe(true)
    expect(attending.canUseAiAssistant).toBe(true)
    expect(attending.canQcReturnEmr).toBe(false)

    const chief = rolePermissions(['CHIEF'])
    expect(chief.canSignInpatientEmr).toBe(true)
    expect(chief.canArchiveInpatientEmr).toBe(true)
    expect(chief.canQcReturnEmr).toBe(false)

    const nurse = rolePermissions(['NURSE'])
    expect(nurse.canManageConsultations).toBe(false)
    expect(nurse.canEditEmr).toBe(false)
    expect(nurse.canSignOutpatientEmr).toBe(false)
    expect(nurse.canSignInpatientEmr).toBe(false)
    expect(nurse.canArchiveInpatientEmr).toBe(false)
    expect(nurse.canUseAiAssistant).toBe(false)
    expect(nurse.canQcReturnEmr).toBe(false)

    const qc = rolePermissions(['QC_OFFICER'])
    expect(qc.showClinicalNav).toBe(true)
    expect(qc.canManageConsultations).toBe(false)
    expect(qc.canEditEmr).toBe(false)
    expect(qc.canSignInpatientEmr).toBe(false)
    expect(qc.canArchiveInpatientEmr).toBe(false)
    expect(qc.canUseAiAssistant).toBe(false)
    expect(qc.canQcReturnEmr).toBe(true)

    const admin = rolePermissions(['ADMIN'])
    expect(admin.showClinicalNav).toBe(false)
    expect(admin.canManageConsultations).toBe(false)
    expect(admin.canEditEmr).toBe(false)
    expect(admin.canSignOutpatientEmr).toBe(false)
    expect(admin.canSignInpatientEmr).toBe(false)
    expect(admin.canArchiveInpatientEmr).toBe(false)
    expect(admin.canUseAiAssistant).toBe(false)
    expect(admin.canQcReturnEmr).toBe(false)
  })

  it('enforces 4 required consultation fields before G-09 and RECORD_SIGNED readonly lock', () => {
    const missing = validateConsultationForAi({
      chiefComplaint: '胸闷2小时',
      presentIllness: '  ',
      pastHistory: '',
      physicalExam: '',
      initialDiagnosis: '待查',
      note: '',
    })
    expect(missing.length).toBe(2)

    const ok = validateConsultationForAi({
      chiefComplaint: '胸闷2小时',
      presentIllness: '活动后加重，无放射痛',
      pastHistory: '无',
      physicalExam: '',
      initialDiagnosis: '冠心病待查',
      note: '',
    })
    expect(ok).toEqual([])

    expect(isConsultationReadonly('SAVED')).toBe(false)
    expect(isConsultationReadonly('RECORD_GENERATED')).toBe(false)
    expect(isConsultationReadonly('RECORD_SIGNED')).toBe(true)
  })

  it('enforces EMR state-machine visibility for conflict blocking, dual-track sign, archive and QC return', () => {
    const resident = rolePermissions(['RESIDENT'])
    const attending = rolePermissions(['ATTENDING'])
    const qc = rolePermissions(['QC_OFFICER'])

    // 未解冲突阻断签字
    const draftWithConflict = sampleRecord({ status: 'DRAFT', emrCategory: 'INPATIENT' })
    expect(emrActionVisibility(attending, draftWithConflict, 1).canSign).toBe(false)
    expect(emrActionVisibility(attending, draftWithConflict, 0).canSign).toBe(true)

    // 门诊病历 RESIDENT 可直签；住院病历 RESIDENT 不可签
    const outpatientDraft = sampleRecord({
      emrCategory: 'OUTPATIENT',
      encounterId: null,
      registrationId: '9001',
      recordType: 'OUTPATIENT_INITIAL',
      status: 'DRAFT',
    })
    expect(emrActionVisibility(resident, outpatientDraft, 0).canSign).toBe(true)
    expect(emrActionVisibility(resident, draftWithConflict, 0).canSign).toBe(false)

    // 未签名不可归档
    expect(emrActionVisibility(attending, draftWithConflict, 0).canArchive).toBe(false)

    // 已签名只读：允许归档、修订、导出与质控退回，禁止保存草稿
    const signed = sampleRecord({ status: 'SIGNED', reviewStage: 'SIGNED', signedAt: '2026-12-21T01:00:00Z' })
    const attendingSigned = emrActionVisibility(attending, signed, 0)
    expect(attendingSigned.canSaveDraft).toBe(false)
    expect(attendingSigned.canSign).toBe(false)
    expect(attendingSigned.canArchive).toBe(true)
    expect(attendingSigned.canAmend).toBe(true)
    expect(attendingSigned.canExport).toBe(true)
    expect(attendingSigned.canQcReturn).toBe(false)
    expect(emrActionVisibility(qc, signed, 0).canQcReturn).toBe(true)

    // 已归档不可重复归档，可修订/导出/质控退回
    const archived = sampleRecord({ status: 'ARCHIVED', reviewStage: 'ARCHIVED', archivedAt: '2026-12-21T02:00:00Z' })
    expect(emrActionVisibility(attending, archived, 0).canArchive).toBe(false)
    expect(emrActionVisibility(attending, archived, 0).canAmend).toBe(true)
    expect(emrActionVisibility(qc, archived, 0).canQcReturn).toBe(true)
  })

  it('supports authenticated Blob download with JSON error unwrapping and internal tool POST', async () => {
    setTokenProvider(() => 'tok-emr-1')
    let seenUrl = ''
    let seenBaseUrl: string | undefined = ''
    let seenAuth = ''
    let seenIdem = ''

    http.defaults.adapter = async (config: InternalAxiosRequestConfig) => {
      seenUrl = config.url ?? ''
      seenBaseUrl = config.baseURL
      seenAuth = String(config.headers.get('Authorization') ?? '')
      seenIdem = String(config.headers.get('Idempotency-Key') ?? '')
      if (seenUrl.includes('/emr-exports/exp-ok/download')) {
        return {
          data: new Blob(['%PDF-1.4 test'], { type: 'application/pdf' }),
          status: 200,
          statusText: 'OK',
          headers: {
            'content-type': 'application/pdf',
            'content-disposition': 'attachment; filename="EMR202612210001.pdf"',
          },
          config,
        }
      }
      if (seenUrl.includes('/emr-exports/exp-403/download')) {
        const errorBlob = new Blob([JSON.stringify({
          code: 50003,
          message: '无权下载该病历导出文件',
          data: null,
          traceId: 'tr-blob-403',
          timestamp: '2026-12-21T01:00:00Z',
        })], { type: 'application/json' })
        throw new AxiosError('Forbidden', 'ERR_BAD_REQUEST', config, undefined, {
          data: errorBlob,
          status: 403,
          statusText: 'Forbidden',
          headers: {} as AxiosHeaders,
          config,
        })
      }
      return {
        data: {
          code: 200,
          message: '成功',
          data: {
            toolName: 'propose_emr_archive',
            status: 'PENDING_CONFIRM',
            result: { recordId: '7001', versionId: '8001' },
            requiresConfirmation: true,
            confirmationId: 'cfm-9001',
            toolCallId: 'tc-9001',
            message: '归档需要医生确认',
          },
          traceId: 'tr-tool-1',
          timestamp: '2026-12-21T01:00:00Z',
        },
        status: 200,
        statusText: 'OK',
        headers: {},
        config,
      }
    }

    const downloaded = await apiGetBlob('/emr-exports/exp-ok/download')
    expect(seenAuth).toBe('Bearer tok-emr-1')
    expect(downloaded.fileName).toBe('EMR202612210001.pdf')
    expect(downloaded.contentType).toContain('application/pdf')
    expect(downloaded.blob.size).toBeGreaterThan(0)

    const blobErr = await apiGetBlob('/emr-exports/exp-403/download').then(() => null, (e: unknown) => e)
    expect(blobErr).toBeInstanceOf(ApiError)
    expect((blobErr as ApiError).code).toBe(50003)
    expect((blobErr as ApiError).traceId).toBe('tr-blob-403')

    const proposed = await apiInternalPost<{ confirmationId: string }>(
      '/internal/inpatient/v1/ai/tools/propose_emr_archive:execute',
      { encounterId: '5001', args: { recordId: '7001', versionId: '8001', archiveType: 'PDF' } },
      'idem-propose-1',
    )
    expect(seenBaseUrl).toBe('')
    expect(seenUrl).toBe('/internal/inpatient/v1/ai/tools/propose_emr_archive:execute')
    expect(seenAuth).toBe('Bearer tok-emr-1')
    expect(seenIdem).toBe('idem-propose-1')
    expect(proposed.confirmationId).toBe('cfm-9001')
  })
})
