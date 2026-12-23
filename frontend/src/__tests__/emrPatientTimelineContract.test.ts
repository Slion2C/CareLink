import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { createPinia, setActivePinia } from 'pinia'
import * as emrApi from '../api/emr'
import type { EmrPatientBox, EmrRecord, EmrTimelineItem, PatientEmrTimeline } from '../api/emr'
import * as allergyApi from '../api/allergy'
import type { AllergyProfileView } from '../api/allergy'
import {
  allergyStatusLabel,
  emrCategoryLabel,
  recordStatusLabel,
  sortEmrTimelineItems,
} from '../components/emr/emrPatientTimeline'
import { useEmrPatientTimeline } from '../composables/useEmrPatientTimeline'

/**
 * AGY 电子病历「当前医生患者盒子 + 个人门诊/住院病历时间轴 + 过敏史」契约测试
 * （严禁编码实现方删改断言）。
 */

function deferred<T>() {
  let resolve: (value: T) => void = () => undefined
  let reject: (reason?: unknown) => void = () => undefined
  const promise = new Promise<T>((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
}

function boxOf(overrides: Partial<EmrPatientBox> = {}): EmrPatientBox {
  return {
    patientId: '10001',
    patientName: '张建国',
    encounterId: 'enc-1',
    inpatientNo: 'IP-DEMO-001',
    wardId: 'W01',
    bedId: 'bed-501-01',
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

function recordOf(overrides: Partial<EmrRecord> = {}): EmrRecord {
  return {
    recordId: 'r-1',
    recordNo: 'EMR-DEMO-1',
    emrCategory: 'INPATIENT',
    encounterId: 'enc-1',
    registrationId: null,
    patientId: '10001',
    recordType: 'DAILY_COURSE',
    title: '日常病程记录（入院第2天）',
    recordDate: '2026-12-23',
    recordSeq: 2,
    templateId: '1',
    templateVersion: '1.0',
    authorDoctorId: '3001',
    departmentId: '1001',
    status: 'DRAFT',
    reviewStage: 'RESIDENT_DRAFT',
    dueRule: null,
    dueAt: null,
    qcStatus: null,
    qcReturnReason: null,
    qcRevisionNotice: false,
    currentVersionId: 'v-1',
    creationSource: 'MANUAL',
    signedAt: null,
    signedBy: null,
    archivedAt: null,
    version: 0,
    createdAt: '2026-12-23T01:00:00Z',
    ...overrides,
  }
}

function itemOf(record: EmrRecord, sections = [{ code: 'chiefComplaint', title: '病情变化', content: '咳嗽较前减轻' }]): EmrTimelineItem {
  return { record, latestVersionNo: 1, sections }
}

function timelineOf(patientId: string, items: EmrTimelineItem[]): PatientEmrTimeline {
  return { patientId, patientName: patientId === '10001' ? '张建国' : '李未知', items }
}

function allergyOf(patientId: string, status = 'NONE_KNOWN'): AllergyProfileView {
  return {
    patientId,
    allergyStatus: status,
    version: 1,
    reviewedBy: '3001',
    reviewedAt: '2026-12-23T00:00:00Z',
    updatedAt: '2026-12-23T00:00:00Z',
    items: status === 'HAS_ALLERGY'
      ? [{
        allergyId: 'a-1',
        allergyType: 'DRUG',
        allergenName: '青霉素',
        reaction: '皮疹',
        severity: 'SEVERE',
        sourceType: 'STAFF_RECORDED',
        status: 'CONFIRMED',
        recordedBy: '3001',
        reviewedBy: '3001',
        reviewedAt: '2026-12-23T00:00:00Z',
        createdAt: '2026-12-23T00:00:00Z',
        updatedAt: '2026-12-23T00:00:00Z',
      }]
      : [],
  }
}

describe('EMR Patient Timeline Contract', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
  })

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('labels allergy/category/status safely and sorts timeline newest first without mutating', () => {
    expect(allergyStatusLabel('UNKNOWN')).toBe('过敏史未核实')
    expect(allergyStatusLabel('UNKNOWN')).not.toContain('无过敏')
    expect(allergyStatusLabel('NONE_KNOWN')).toBe('未记录已知过敏')
    expect(allergyStatusLabel('HAS_ALLERGY')).toBe('有过敏史')
    expect(allergyStatusLabel(null)).toBe('过敏史未获取')
    expect(allergyStatusLabel('')).toBe('过敏史未获取')

    expect(emrCategoryLabel('INPATIENT')).toBe('住院病历')
    expect(emrCategoryLabel('OUTPATIENT')).toBe('门诊病历')
    expect(recordStatusLabel('DRAFT')).toBe('草稿')
    expect(recordStatusLabel('SIGNED')).toBe('已签名')

    const input: EmrTimelineItem[] = [
      itemOf(recordOf({ recordId: 'old', recordDate: '2024-03-18' })),
      itemOf(recordOf({ recordId: 'newest', recordDate: '2026-12-23' })),
      itemOf(recordOf({ recordId: 'mid', recordDate: '2026-08-15' })),
    ]
    const sorted = sortEmrTimelineItems(input)
    expect(sorted.map((row) => row.record.recordId)).toEqual(['newest', 'mid', 'old'])
    expect(input.map((row) => row.record.recordId)).toEqual(['old', 'newest', 'mid'])
  })

  it('useEmrPatientTimeline loads patient boxes, auto-selects first patient, timeline and allergy', async () => {
    const patientsSpy = vi.spyOn(emrApi, 'fetchEmrPatients').mockResolvedValue([
      boxOf(),
      boxOf({ patientId: '10005', inpatientNo: 'IP-DEMO-002', encounterId: 'enc-2' }),
    ])
    const timelineSpy = vi.spyOn(emrApi, 'fetchPatientEmrTimeline').mockImplementation(async (patientId) => (
      patientId === '10001'
        ? timelineOf('10001', [
          itemOf(recordOf({ recordId: 'r-old', emrCategory: 'OUTPATIENT', recordDate: '2024-03-18', title: '门诊复诊病历' })),
          itemOf(recordOf({ recordId: 'r-new', emrCategory: 'INPATIENT', recordDate: '2026-12-23' })),
        ])
        : timelineOf('10005', [
          itemOf(recordOf({ recordId: 'r-other', patientId: '10005', emrCategory: 'OUTPATIENT' })),
        ])
    ))
    const allergySpy = vi.spyOn(allergyApi, 'getAllergyProfile').mockImplementation(async (patientId) => (
      allergyOf(patientId, patientId === '10001' ? 'NONE_KNOWN' : 'HAS_ALLERGY')
    ))

    const station = useEmrPatientTimeline()
    expect(station.patients.value).toEqual([])
    expect(station.selectedPatientId.value).toBe('')
    await station.loadPatients()

    expect(patientsSpy).toHaveBeenCalledTimes(1)
    expect(station.patients.value.map((row) => row.patientId)).toEqual(['10001', '10005'])
    expect(station.selectedPatientId.value).toBe('10001')
    expect(station.selectedPatient.value?.inpatientNo).toBe('IP-DEMO-001')
    expect(timelineSpy).toHaveBeenCalledWith('10001')
    expect(allergySpy).toHaveBeenCalledWith('10001', { purpose: 'INPATIENT_RECORD', encounterId: 'enc-1' })
    expect(station.timeline.value.map((row) => row.record.recordId)).toEqual(['r-new', 'r-old'])
    expect(station.allergyProfile.value?.allergyStatus).toBe('NONE_KNOWN')

    await station.selectPatient(boxOf({ patientId: '10005', inpatientNo: 'IP-DEMO-002', encounterId: 'enc-2' }))
    expect(station.selectedPatientId.value).toBe('10005')
    expect(station.timeline.value[0].record.recordId).toBe('r-other')
    expect(station.allergyProfile.value?.allergyStatus).toBe('HAS_ALLERGY')
  })

  it('drops stale timeline/allergy responses, isolates failures and never fakes UNKNOWN allergy as no allergy', async () => {
    const firstTimeline = deferred<PatientEmrTimeline>()
    const secondTimeline = deferred<PatientEmrTimeline>()
    const firstAllergy = deferred<AllergyProfileView>()
    const secondAllergy = deferred<AllergyProfileView>()
    vi.spyOn(emrApi, 'fetchEmrPatients').mockResolvedValue([
      boxOf(),
      boxOf({ patientId: '10002', encounterId: 'enc-2', allergyStatus: 'UNKNOWN' }),
    ])
    const timelineSpy = vi.spyOn(emrApi, 'fetchPatientEmrTimeline')
      .mockImplementationOnce(() => firstTimeline.promise)
      .mockImplementationOnce(() => secondTimeline.promise)
    const allergySpy = vi.spyOn(allergyApi, 'getAllergyProfile')
      .mockImplementationOnce(() => firstAllergy.promise)
      .mockImplementationOnce(() => secondAllergy.promise)

    const station = useEmrPatientTimeline()
    station.patients.value = [
      boxOf(),
      boxOf({ patientId: '10002', encounterId: 'enc-2', allergyStatus: 'UNKNOWN' }),
    ]
    const slow = station.selectPatient(boxOf())
    const fast = station.selectPatient(boxOf({ patientId: '10002', encounterId: 'enc-2', allergyStatus: 'UNKNOWN' }))
    secondTimeline.resolve(timelineOf('10002', [itemOf(recordOf({ recordId: 'r-2', patientId: '10002' }))]))
    secondAllergy.resolve(allergyOf('10002', 'UNKNOWN'))
    await fast
    expect(station.selectedPatientId.value).toBe('10002')
    expect(station.timeline.value[0].record.recordId).toBe('r-2')
    expect(station.allergyProfile.value?.allergyStatus).toBe('UNKNOWN')

    firstTimeline.resolve(timelineOf('10001', [itemOf(recordOf({ recordId: 'r-1' }))]))
    firstAllergy.resolve(allergyOf('10001', 'NONE_KNOWN'))
    await slow
    expect(station.selectedPatientId.value).toBe('10002')
    expect(station.timeline.value[0].record.recordId).toBe('r-2')
    expect(station.allergyProfile.value?.allergyStatus).toBe('UNKNOWN')

    // 过敏史请求失败：不得伪造为“无过敏”，只记录错误
    timelineSpy.mockResolvedValueOnce(timelineOf('10002', []))
    allergySpy.mockRejectedValueOnce(new Error('过敏史服务暂不可用'))
    await expect(station.selectPatient(boxOf({ patientId: '10002', encounterId: 'enc-2', allergyStatus: 'UNKNOWN' })))
      .resolves.toBeUndefined()
    expect(station.allergyProfile.value).toBeNull()
    expect(station.allergyError.value).toContain('过敏史服务暂不可用')
    expect(station.timelineError.value).toBe('')
  })

  it('EmrWorkbenchView renders patient boxes, allergy panel and patient timeline while keeping EMR editing capabilities', () => {
    const view = readFileSync(resolve(__dirname, '../views/EmrWorkbenchView.vue'), 'utf8')

    expect(view).toContain('useEmrPatientTimeline')
    expect(view).toContain('emr-patient-box')
    expect(view).toContain('患者病历')
    expect(view).toContain('selectPatient')
    expect(view).toContain('patients')
    expect(view).toContain('allergyStatusLabel')
    expect(view).toContain('过敏史')
    expect(view).toContain('allergyProfile')
    expect(view).toContain('allergyError')
    expect(view).toContain('emr-timeline')
    expect(view).toContain('emrCategoryLabel')
    expect(view).toContain('recordStatusLabel')
    expect(view).toContain('最近')
    expect(view).toContain('timeline')

    // 恢复既有门诊/route query 电子病历加载路径：挂载时必须同时保留 loadRecords 与 loadPatients
    const mountStart = view.indexOf('onMounted(async () => {')
    expect(mountStart).toBeGreaterThanOrEqual(0)
    const mountEnd = view.indexOf('\n})', mountStart)
    expect(mountEnd).toBeGreaterThan(mountStart)
    const mountBlock = view.slice(mountStart, mountEnd)
    expect(mountBlock).toContain('editor.loadRecords()')
    expect(mountBlock).toContain('timelineStation.loadPatients()')
    expect(view).toContain("editor.store.registrationId")
    expect(view).toContain("editor.store.encounterId")

    // 既有电子病历编辑能力与权限保留
    expect(view).toContain('const { canEditEmr, canUseAiAssistant } = useRolePermissions()')
    expect(view).toContain('v-if="canEditEmr"')
    expect(view).toContain('v-if="canUseAiAssistant"')
    expect(view).toContain('editor.createRecord')
    expect(view).toContain('editor.saveDraft()')
    expect(view).toContain('editor.sign(attestation)')
    expect(view).toContain('editor.confirmArchive()')
    expect(view).not.toContain('AI 调取历史病历填写')
    expect(view).not.toContain('storageUri')
    expect(view).not.toContain("baseURL: ''")
    expect(view.includes("from '@/api") || view.includes('from "@/api')).toBe(false)
  })
})
