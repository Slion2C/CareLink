import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

vi.mock('vue-router', () => ({
  useRoute: () => ({ query: {}, path: '/emr' }),
  useRouter: () => ({ replace: vi.fn(), push: vi.fn() }),
}))

vi.mock('../api/emr', () => ({
  fetchEmrTemplates: vi.fn(),
  fetchInpatientRecords: vi.fn(),
  fetchOutpatientRecords: vi.fn(),
  fetchEmrRecord: vi.fn(),
  fetchEmrVersions: vi.fn(),
  fetchEmrConflicts: vi.fn(),
  fetchEmrEvidence: vi.fn(),
  validateEmr: vi.fn(),
  signEmr: vi.fn(),
  saveEmrDraft: vi.fn(),
  submitEmrReview: vi.fn(),
  withdrawEmrReview: vi.fn(),
  amendEmr: vi.fn(),
  archiveEmr: vi.fn(),
  exportEmr: vi.fn(),
  resolveEmrConflict: vi.fn(),
  fetchEmrDiff: vi.fn(),
  createInpatientRecord: vi.fn(),
  createOutpatientRecord: vi.fn(),
}))

import * as emrApi from '../api/emr'
import { useAuthStore } from '../stores/auth'
import { useEmrEditorStore } from '../stores/emrEditor'
import { useEmrEditor } from '../composables/useEmrEditor'
import { labelOf } from '../utils/labels'
import type { EmrRecord } from '../api/emr'

const SRC_ROOT = resolve(__dirname, '..')

function makePendingRecord(): EmrRecord {
  return {
    recordId: 'r-sign-1',
    recordNo: 'EMR-20261223-1305',
    emrCategory: 'INPATIENT',
    encounterId: 'e-1',
    registrationId: null,
    patientId: '10004',
    recordType: 'WARD_ROUND',
    title: '查房记录',
    recordDate: '2026-12-23',
    recordSeq: 1,
    templateId: 'TPL_FIRST_COURSE',
    templateVersion: '1.0',
    authorDoctorId: '3001',
    departmentId: '1001',
    status: 'PENDING_SIGN',
    reviewStage: 'ATTENDING_REVIEW',
    dueRule: '查房记录 24 小时内完成',
    dueAt: null,
    qcStatus: 'ON_TIME',
    qcReturnReason: '诊断依据不充分，请补充心电图与心肌酶结果',
    qcRevisionNotice: false,
    currentVersionId: 'v-3',
    creationSource: 'MANUAL',
    signedAt: null,
    signedBy: null,
    archivedAt: null,
    version: 3,
    createdAt: '2026-12-23T07:00:00Z',
  }
}

describe('EMR 签名警告放行（overrideReason）与版本文案契约', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
  })

  it('版本来源码 MANUAL_EDIT / MANUAL / AMENDMENT 映射清晰中文', () => {
    expect(labelOf('MANUAL_EDIT')).toBe('手工编辑')
    expect(labelOf('MANUAL')).toBe('手工录入')
    expect(labelOf('AMENDMENT')).toBe('医生修订')
  })

  it('签名遇 overrideReason 警告时打开放行弹窗并拉取警告明细，填写后二次签名带 overrideReason 成功', async () => {
    const auth = useAuthStore()
    auth.setSession({
      token: 'tok',
      userId: '90003',
      username: '张志强',
      roles: ['DOCTOR', 'ATTENDING'],
      wardIds: ['W01'],
      departmentId: '1001',
      workspace: 'INPATIENT',
    })
    const store = useEmrEditorStore()
    store.category = 'INPATIENT'
    store.encounterId = 'e-1'
    store.current = makePendingRecord()
    store.conflicts = []

    const signedRecord: EmrRecord = { ...makePendingRecord(), status: 'SIGNED', reviewStage: 'SIGNED' }
    vi.mocked(emrApi.signEmr)
      .mockRejectedValueOnce(new Error('存在警告，签名前必须填写 overrideReason'))
      .mockResolvedValueOnce({
        recordId: 'r-sign-1',
        versionId: 'v-3',
        signatureId: 'sig-1',
        status: 'SIGNED',
        signedAt: '2026-12-26T01:20:00Z',
        contentHash: 'hash-1',
      })
    vi.mocked(emrApi.validateEmr).mockResolvedValueOnce({
      recordId: 'r-sign-1',
      versionId: 'v-3',
      valid: true,
      blockingCount: 0,
      warningCount: 1,
      issues: [{
        code: 'ALLERGY_SERVICE_UNAVAILABLE',
        severity: 'WARNING',
        sectionCode: null,
        fieldCode: null,
        message: '过敏服务暂不可用，不能按无过敏处理',
        blocking: false,
      }],
    })
    vi.mocked(emrApi.fetchEmrRecord).mockResolvedValue(signedRecord)
    vi.mocked(emrApi.fetchEmrVersions).mockResolvedValue([])
    vi.mocked(emrApi.fetchEmrConflicts).mockResolvedValue([])
    vi.mocked(emrApi.fetchEmrEvidence).mockResolvedValue([])

    const editor = useEmrEditor()
    await editor.sign('已阅读并确认病历内容')

    expect(editor.signOverrideOpen.value).toBe(true)
    expect(editor.signOverrideWarnings.value).toContain('过敏服务暂不可用，不能按无过敏处理')

    editor.signOverrideReason.value = '已床旁核实患者无已知过敏史，接口降级已知晓放行'
    await editor.confirmSignWithOverride()

    expect(emrApi.signEmr).toHaveBeenCalledTimes(2)
    expect(vi.mocked(emrApi.signEmr).mock.calls[1][1]).toMatchObject({
      versionId: 'v-3',
      attestation: '已阅读并确认病历内容',
      reviewed: true,
      overrideReason: '已床旁核实患者无已知过敏史，接口降级已知晓放行',
    })
    expect(editor.signOverrideOpen.value).toBe(false)
    expect(store.current?.status).toBe('SIGNED')
  })

  it('EmrWorkbenchView 含签名警告放行弹窗且全仓 .vue 保持 ≤500 行', () => {
    const viewSrc = readFileSync(resolve(SRC_ROOT, 'views/EmrWorkbenchView.vue'), 'utf8')
    expect(viewSrc).toContain('signOverrideOpen')
    expect(viewSrc).toContain('confirmSignWithOverride')
    expect(viewSrc.split(/\r?\n/).length).toBeLessThanOrEqual(500)

    const mainSrc = readFileSync(resolve(SRC_ROOT, 'components/emr/EmrWorkbenchMain.vue'), 'utf8')
    expect(mainSrc).toContain('editor.sign(attestation)')
    expect(mainSrc.split(/\r?\n/).length).toBeLessThanOrEqual(500)
  })
})
