import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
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

function deferred<T>() {
  let resolveRaw: (value: T | PromiseLike<T>) => void = () => undefined
  let rejectRaw: (reason?: unknown) => void = () => undefined
  const promise = new Promise<T>((done, fail) => {
    resolveRaw = done
    rejectRaw = fail
  })
  return { promise, resolve: (value: T) => resolveRaw(value), reject: rejectRaw }
}

function boxOf(overrides: Partial<EmrPatientBox> = {}): EmrPatientBox {
  return {
    patientId: '10001',
    patientName: '张建国',
    encounterId: 'enc-1',
    inpatientNo: 'IP-20261223-1001',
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
    recordNo: 'EMR-20261223-1201',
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

function itemOf(record: EmrRecord): EmrTimelineItem {
  return {
    record,
    latestVersionNo: 1,
    sections: [{ code: 'chiefComplaint', title: '病情变化', content: '咳嗽较前减轻' }],
  }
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

describe('EMR patient timeline behavior', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('maps labels safely and sorts timeline newest first without mutating input', () => {
    expect(allergyStatusLabel('UNKNOWN')).toBe('过敏史未核实')
    expect(allergyStatusLabel('UNKNOWN')).not.toContain('无过敏')
    expect(allergyStatusLabel('NONE_KNOWN')).toBe('未记录已知过敏')
    expect(allergyStatusLabel('HAS_ALLERGY')).toBe('有过敏史')
    expect(allergyStatusLabel('')).toBe('过敏史未获取')
    expect(allergyStatusLabel(null)).toBe('过敏史未获取')

    expect(emrCategoryLabel('INPATIENT')).toBe('住院病历')
    expect(emrCategoryLabel('OUTPATIENT')).toBe('门诊病历')
    expect(emrCategoryLabel('OTHER')).toBe('未知病历')
    expect(emrCategoryLabel(null)).toBe('未知病历')

    expect(recordStatusLabel('DRAFT')).toBe('草稿')
    expect(recordStatusLabel('PENDING_SIGN')).toBe('待签名')
    expect(recordStatusLabel('SIGNED')).toBe('已签名')
    expect(recordStatusLabel('ARCHIVED')).toBe('已归档')
    expect(recordStatusLabel('RETURNED_QC')).toBe('质控退回')
    expect(recordStatusLabel('VOID')).toBe('已作废')

    const input: EmrTimelineItem[] = [
      itemOf(recordOf({ recordId: 'old', recordDate: '2024-03-18' })),
      itemOf(recordOf({ recordId: 'empty-date', recordDate: '', createdAt: '2026-12-23T09:00:00Z' })),
      itemOf(recordOf({
        recordId: 'same-date-older',
        recordDate: '2026-12-23',
        createdAt: '2026-12-23T01:00:00Z',
      })),
      itemOf(recordOf({
        recordId: 'same-date-newer',
        recordDate: '2026-12-23',
        createdAt: '2026-12-23T05:00:00Z',
      })),
      itemOf(recordOf({ recordId: 'mid', recordDate: '2026-08-15' })),
    ]
    const sorted = sortEmrTimelineItems(input)
    expect(sorted.map((row) => row.record.recordId)).toEqual([
      'same-date-newer',
      'same-date-older',
      'mid',
      'old',
      'empty-date',
    ])
    expect(sorted).not.toBe(input)
    expect(input.map((row) => row.record.recordId)).toEqual([
      'old',
      'empty-date',
      'same-date-older',
      'same-date-newer',
      'mid',
    ])
  })

  it('orders same-day records by clinical sequence, discharge leftmost and admission rightmost', () => {
    const day = '2026-12-25'
    const input: EmrTimelineItem[] = [
      itemOf(recordOf({ recordId: 'adm', recordType: 'ADMISSION', recordDate: day, recordSeq: 1, createdAt: '2026-12-25T08:00:00Z' })),
      itemOf(recordOf({ recordId: 'dis', recordType: 'DISCHARGE', recordDate: day, recordSeq: 1, createdAt: '2026-12-25T01:00:00Z' })),
      itemOf(recordOf({ recordId: 'first', recordType: 'FIRST_COURSE', recordDate: day, recordSeq: 1, createdAt: '2026-12-25T07:00:00Z' })),
      itemOf(recordOf({ recordId: 'daily1', recordType: 'DAILY_COURSE', recordDate: day, recordSeq: 1, createdAt: '2026-12-25T06:00:00Z' })),
      itemOf(recordOf({ recordId: 'daily2', recordType: 'DAILY_COURSE', recordDate: day, recordSeq: 2, createdAt: '2026-12-25T05:00:00Z' })),
    ]
    expect(sortEmrTimelineItems(input).map((row) => row.record.recordId)).toEqual([
      'dis',
      'daily2',
      'daily1',
      'first',
      'adm',
    ])
  })

  it('loadPatients auto-selects first, preserves existing selection, clears on empty list and reports failure without throwing', async () => {
    const box10001 = boxOf()
    const box10005 = boxOf({
      patientId: '10005',
      patientName: '周过敏',
      inpatientNo: 'IP-20261224-1002',
      encounterId: 'enc-2',
      allergyStatus: 'HAS_ALLERGY',
    })
    const patientsSpy = vi.spyOn(emrApi, 'fetchEmrPatients')
      .mockResolvedValueOnce([box10001, box10005])
      .mockResolvedValueOnce([box10005])
      .mockResolvedValueOnce([])
    const timelineSpy = vi.spyOn(emrApi, 'fetchPatientEmrTimeline')
      .mockImplementation(async (patientId) => timelineOf(patientId, [
        itemOf(recordOf({
          recordId: patientId === '10001' ? 'r-1' : 'r-2',
          patientId,
        })),
      ]))
    const allergySpy = vi.spyOn(allergyApi, 'getAllergyProfile')
      .mockImplementation(async (patientId) => (
        allergyOf(patientId, patientId === '10001' ? 'NONE_KNOWN' : 'HAS_ALLERGY')
      ))

    const station = useEmrPatientTimeline()
    await station.loadPatients()
    expect(patientsSpy).toHaveBeenCalledTimes(1)
    expect(station.selectedPatientId.value).toBe('10001')
    expect(station.selectedPatient.value?.inpatientNo).toBe('IP-20261223-1001')
    expect(station.timeline.value.map((row) => row.record.recordId)).toEqual(['r-1'])
    expect(station.allergyProfile.value?.allergyStatus).toBe('NONE_KNOWN')

    await station.selectPatient(box10005)
    expect(station.selectedPatientId.value).toBe('10005')
    expect(station.timeline.value.map((row) => row.record.recordId)).toEqual(['r-2'])
    expect(station.allergyProfile.value?.allergyStatus).toBe('HAS_ALLERGY')

    await station.loadPatients()
    expect(station.selectedPatientId.value).toBe('10005')
    expect(station.selectedPatient.value?.inpatientNo).toBe('IP-20261224-1002')

    await station.loadPatients()
    expect(station.patients.value).toEqual([])
    expect(station.selectedPatientId.value).toBe('')
    expect(station.timeline.value).toEqual([])
    expect(station.allergyProfile.value).toBeNull()
    expect(timelineSpy).toHaveBeenCalled()
    expect(allergySpy).toHaveBeenCalledWith('10005', { purpose: 'INPATIENT_RECORD', encounterId: 'enc-2' })

    patientsSpy.mockRejectedValueOnce(new Error('患者列表暂不可用'))
    await expect(station.loadPatients()).resolves.toBeUndefined()
    expect(station.patientsError.value).toContain('患者列表暂不可用')
    expect(station.loadingPatients.value).toBe(false)
  })

  it('loadPatients prefers route/preferred encounterId (周过敏) over first patient and falls back safely when unmatched', async () => {
    const box10004 = boxOf({
      patientId: '10004',
      patientName: '孙降级',
      inpatientNo: 'IP-20261221-1003',
      encounterId: 'enc-3',
    })
    const box10005 = boxOf({
      patientId: '10005',
      patientName: '周过敏',
      inpatientNo: 'IP-20261224-1002',
      encounterId: 'enc-2',
      allergyStatus: 'HAS_ALLERGY',
    })
    vi.spyOn(emrApi, 'fetchEmrPatients').mockResolvedValue([box10004, box10005])
    const timelineSpy = vi.spyOn(emrApi, 'fetchPatientEmrTimeline')
      .mockImplementation(async (patientId) => timelineOf(patientId, [
        itemOf(recordOf({
          recordId: patientId === '10005' ? 'r-10005' : 'r-10004',
          patientId,
          encounterId: patientId === '10005' ? 'enc-2' : 'enc-3',
        })),
      ]))
    const allergySpy = vi.spyOn(allergyApi, 'getAllergyProfile')
      .mockImplementation(async (patientId) => (
        allergyOf(patientId, patientId === '10005' ? 'HAS_ALLERGY' : 'UNKNOWN')
      ))

    // 传入 preferred encounterId 参数：选中周过敏而不是列表首个孙降级
    const station = useEmrPatientTimeline()
    await station.loadPatients('enc-2')
    expect(station.selectedPatientId.value).toBe('10005')
    expect(station.selectedPatient.value?.patientName).toBe('周过敏')
    expect(station.selectedPatient.value?.encounterId).toBe('enc-2')
    expect(station.timeline.value.map((row) => row.record.recordId)).toEqual(['r-10005'])
    expect(allergySpy).toHaveBeenLastCalledWith('10005', { purpose: 'INPATIENT_RECORD', encounterId: 'enc-2' })
    expect(timelineSpy).toHaveBeenLastCalledWith('10005')

    // 匹配不到 preferred encounterId：回退现有选择/首个患者，不抛错不白屏
    await station.loadPatients('enc-not-accessible')
    expect(station.selectedPatientId.value).toBe('10005')
    expect(station.patients.value.map((row) => row.patientId)).toEqual(['10004', '10005'])

    // 通过 route.query 来源注入 encounterId 时 loadPatients() 自动按它选中
    const routed = useEmrPatientTimeline(() => 'enc-2')
    await routed.loadPatients()
    expect(routed.selectedPatientId.value).toBe('10005')
    expect(routed.selectedPatient.value?.patientName).toBe('周过敏')

    // 已在页面时按 query encounterId 切换患者盒子；匹配不到返回 false 保留当前患者
    await routed.selectEncounter('enc-3')
    expect(routed.selectedPatientId.value).toBe('10004')
    expect(routed.selectedPatient.value?.patientName).toBe('孙降级')
    expect(await routed.selectEncounter('enc-not-accessible')).toBe(false)
    expect(routed.selectedPatientId.value).toBe('10004')
  })

  it('EmrWorkbenchView reads route.query.encounterId, passes it to patient loading and watches query changes with fallback', () => {
    const view = readFileSync(resolve(__dirname, '../views/EmrWorkbenchView.vue'), 'utf8')
    expect(view).toContain("typeof route.query.encounterId === 'string'")
    expect(view).toContain('useEmrPatientTimeline(routeEncounterId)')
    expect(view).toMatch(/watch\(\(\) => route\.query\.encounterId/)
    expect(view).toContain('timelineStation.selectEncounter(encounterId)')
    expect(view).toContain('timelineStation.loadPatients(encounterId)')
    expect(view).toContain('timelineStation.selectedPatient.value ?? timelineStation.patients.value[0]')
    expect(view).toContain('await timelineStation.loadPatients()')
    // MINOR：手动点击患者盒子同步 URL query（router.replace），无效 query 回退时补载回退患者记录
    expect(view).toContain('syncRouteEncounterId(box.encounterId)')
    expect(view).toContain('query: { ...route.query, encounterId }')
    expect(view).toContain('if (syncSelectedPatientContext())')
    expect(view).toContain('void editor.loadRecords()')
  })

  it('drops stale timeline/allergy responses on rapid switching and keeps allergy failures unknown', async () => {
    const firstTimeline = deferred<PatientEmrTimeline>()
    const secondTimeline = deferred<PatientEmrTimeline>()
    const firstAllergy = deferred<AllergyProfileView>()
    const secondAllergy = deferred<AllergyProfileView>()
    const timelineSpy = vi.spyOn(emrApi, 'fetchPatientEmrTimeline')
      .mockImplementationOnce(() => firstTimeline.promise)
      .mockImplementationOnce(() => secondTimeline.promise)
    const allergySpy = vi.spyOn(allergyApi, 'getAllergyProfile')
      .mockImplementationOnce(() => firstAllergy.promise)
      .mockImplementationOnce(() => secondAllergy.promise)

    const station = useEmrPatientTimeline()
    station.patients.value = [boxOf(), boxOf({
      patientId: '10002',
      encounterId: 'enc-2',
      allergyStatus: 'UNKNOWN',
    })]
    const slow = station.selectPatient(boxOf())
    const fast = station.selectPatient(boxOf({
      patientId: '10002',
      encounterId: 'enc-2',
      allergyStatus: 'UNKNOWN',
    }))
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

    timelineSpy.mockResolvedValueOnce(timelineOf('10002', []))
    allergySpy.mockRejectedValueOnce(new Error('过敏史服务暂不可用'))
    await expect(station.selectPatient(boxOf({
      patientId: '10002',
      encounterId: 'enc-2',
      allergyStatus: 'UNKNOWN',
    }))).resolves.toBeUndefined()
    expect(station.allergyProfile.value).toBeNull()
    expect(station.allergyError.value).toContain('过敏史服务暂不可用')
    expect(station.timelineError.value).toBe('')
    expect(station.timelineLoading.value).toBe(false)
    expect(station.allergyLoading.value).toBe(false)

    timelineSpy.mockRejectedValueOnce(new Error('时间轴服务暂不可用'))
    allergySpy.mockResolvedValueOnce(allergyOf('10002', 'UNKNOWN'))
    await station.selectPatient(boxOf({
      patientId: '10002',
      encounterId: 'enc-2',
      allergyStatus: 'UNKNOWN',
    }))
    expect(station.timeline.value).toEqual([])
    expect(station.timelineError.value).toContain('时间轴服务暂不可用')
    expect(station.allergyProfile.value?.allergyStatus).toBe('UNKNOWN')
    expect(station.allergyError.value).toBe('')
  })

  it('EmrWorkbenchView renders patient boxes and the record book while keeping existing EMR actions', () => {
    const view = readFileSync(resolve(__dirname, '../views/EmrWorkbenchView.vue'), 'utf8')
    const book = readFileSync(resolve(__dirname, '../components/emr/EmrRecordBook.vue'), 'utf8')
    const composable = readFileSync(resolve(__dirname, '../composables/useEmrPatientTimeline.ts'), 'utf8')

    expect(view).toContain('useEmrPatientTimeline')
    expect(view).toContain('emr-patient-box')
    expect(view).toContain('患者病历')
    expect(view).toContain('当前暂无在管患者')
    expect(view).toContain('selectPatientBox(box)')
    expect(view).toContain('EmrRecordBook')
    expect(view).toContain('buildEmrBookPages')
    expect(view).toContain('clampEmrBookPage')
    expect(view).toContain('bookPageIndex')
    expect(view).toContain(':pages="bookPages"')
    expect(view).toContain('@open-record')
    expect(view).toContain('@retry-allergy')
    expect(view).not.toMatch(/v-for="\(item,\s*index\)\s+in\s+timelineStation\.timeline\.value"/)
    expect(view).toContain('过敏史')
    expect(view).toContain('allergyStatusLabel')
    expect(view).toContain('allergyProfile')
    expect(view).toContain('allergyError')
    expect(view).toContain('emr-timeline')
    expect(view).toContain('emrCategoryLabel')
    expect(view).toContain('recordStatusLabel')
    expect(view).toContain('最近')
    expect(view).toContain('openTimelineRecord')
    expect(view).toContain('timelineReadonlyHint')
    expect(view).toContain('门诊病历请在门诊工作站编辑')
    expect(view).toContain('editor.store.adoptTrack(lockedTrack.value ?? \'INPATIENT\')')
    expect(view).toContain('editor.store.encounterId = box.encounterId')
    expect(view).toContain('await editor.loadTemplates()')
    expect(view).toContain('await timelineStation.loadPatients()')
    expect(view.indexOf('await editor.loadTemplates()')).toBeLessThan(view.indexOf('await timelineStation.loadPatients()'))

    expect(view).toContain('const { canEditEmr, canUseAiAssistant } = useRolePermissions()')
    expect(view).toContain('v-if="canEditEmr"')
    expect(view).toContain('v-if="canUseAiAssistant"')
    expect(view).toContain('v-if="!lockedTrack"')
    expect(view).toContain('editor.createRecord')
    expect(view).toContain('editor.saveDraft()')
    expect(view).toContain('editor.sign(attestation)')
    expect(view).toContain('editor.confirmArchive()')
    expect(view).not.toContain('AI 调取历史病历填写')
    expect(view).not.toContain('storageUri')
    expect(view).not.toContain("baseURL: ''")
    expect(view.includes("from '@/api") || view.includes('from "@/api')).toBe(false)

    expect(book).toContain('过敏史')
    expect(book).toContain('未记录已知过敏')
    expect(book).toContain('过敏史未核实，禁止默认视为无过敏')
    expect(book).toContain('过敏史未获取')
    expect(book).toContain('打开病历/编辑')
    expect(book).toContain('emrCategoryLabel')
    expect(book).toContain('recordStatusLabel')
    expect(book).toContain('最近')

    expect(composable).toContain('fetchEmrPatients')
    expect(composable).toContain('fetchPatientEmrTimeline')
    expect(composable).toContain('getAllergyProfile')
    expect(composable).toContain("purpose: 'INPATIENT_RECORD'")
    expect(composable).toContain('sortEmrTimelineItems')
  })

  it('keeps outpatient workstation context while mount still loads existing records and patient boxes independently', () => {
    const view = readFileSync(resolve(__dirname, '../views/EmrWorkbenchView.vue'), 'utf8')

    const mountStart = view.indexOf('onMounted(async () => {')
    const mountEnd = view.indexOf('\n})', mountStart)
    expect(mountStart).toBeGreaterThanOrEqual(0)
    expect(mountEnd).toBeGreaterThan(mountStart)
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
    expect(selectBlock).toContain("if (lockedTrack.value !== 'OUTPATIENT')")
    expect(selectBlock).toContain("editor.store.adoptTrack(lockedTrack.value ?? 'INPATIENT')")
    expect(selectBlock).toContain('editor.store.encounterId = box.encounterId')
    expect(selectBlock).not.toContain('registrationId')

    const openStart = view.indexOf('async function openTimelineRecord')
    const openEnd = view.indexOf('function switchCategory', openStart)
    expect(openStart).toBeGreaterThanOrEqual(0)
    expect(openEnd).toBeGreaterThan(openStart)
    const openBlock = view.slice(openStart, openEnd)
    expect(openBlock).toContain("editor.store.adoptTrack('OUTPATIENT')")
    expect(openBlock).toContain('editor.store.registrationId = item.record.registrationId')
  })

  it('outpatient EMR context selects patient by preferredPatientId and queries allergy with OUTPATIENT purpose', async () => {
    const box10005 = boxOf({
      patientId: '10005',
      patientName: '周过敏',
      encounterId: 'enc-2',
      allergyStatus: 'HAS_ALLERGY',
    })
    const box10001 = boxOf({
      patientId: '10001',
      patientName: '张心内',
      encounterId: 'enc-1',
      allergyStatus: 'NONE_KNOWN',
    })
    vi.spyOn(emrApi, 'fetchEmrPatients').mockResolvedValue([box10005, box10001])
    vi.spyOn(emrApi, 'fetchPatientEmrTimeline').mockResolvedValue(timelineOf('10001', []))
    const allergySpy = vi.spyOn(allergyApi, 'getAllergyProfile').mockResolvedValue(allergyOf('10001', 'NONE_KNOWN'))

    const station = useEmrPatientTimeline(() => '', {
      preferredPatientId: () => '10001',
      allergyContext: () => ({ purpose: 'OUTPATIENT', registrationId: '61001' }),
    })
    await station.loadPatients()

    expect(station.selectedPatientId.value).toBe('10001')
    expect(station.selectedPatient.value?.patientName).toBe('张心内')
    expect(allergySpy).toHaveBeenCalledWith('10001', { purpose: 'OUTPATIENT', registrationId: '61001' })
  })
})
