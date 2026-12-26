import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import type { EmrPatientBox, EmrRecord, EmrTimelineItem } from '../api/emr'
import type { AllergyProfileView } from '../api/allergy'
import {
  buildEmrBookPages,
  clampEmrBookPage,
  emrCategoryLabel,
  recordStatusLabel,
} from '../components/emr/emrPatientTimeline'

/**
 * AGY 电子病历「可翻页书本」契约测试：
 * 第 1 页为患者档案与过敏史，其后每份病历一页（最近优先，第 1 条记录页标记“最近”）；
 * EmrRecordBook 组件支持上一页/下一页、键盘左右键、3D 翻页动画、页码与目录跳转，
 * 并保留过敏史、门诊/住院标签、状态、章节正文与打开/编辑病历能力。
 * 严禁编码实现方删改断言。
 */

function boxOf(overrides: Partial<EmrPatientBox> = {}): EmrPatientBox {
  return {
    patientId: '10001',
    patientName: '张建国',
    encounterId: 'enc-1',
    inpatientNo: 'IP-20261223-1001',
    wardId: 'W01',
    bedId: '501-01',
    admissionDiagnosisName: '社区获得性肺炎',
    admissionTime: '2026-12-21T02:00:00Z',
    status: 'IN_HOSPITAL',
    allergyStatus: 'NONE_KNOWN',
    recordCount: 2,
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

function allergyOf(status: string): AllergyProfileView {
  return {
    patientId: '10001',
    allergyStatus: status,
    version: 1,
    reviewedBy: '3001',
    reviewedAt: '2026-12-23T00:00:00Z',
    updatedAt: '2026-12-23T00:00:00Z',
    items: [],
  }
}

describe('EMR Record Book Contract', () => {
  it('buildEmrBookPages creates profile page then one page per record newest-first', () => {
    const older = itemOf(recordOf({ recordId: 'old', title: '门诊复诊病历', emrCategory: 'OUTPATIENT', recordDate: '2024-03-18' }))
    const newer = itemOf(recordOf({ recordId: 'new', title: '日常病程记录（入院第2天）', recordDate: '2026-12-23' }))
    // 即使传入乱序也按最近优先排列
    const pages = buildEmrBookPages(boxOf(), [older, newer])

    expect(pages).toHaveLength(3)
    expect(pages[0]).toMatchObject({ kind: 'PROFILE', title: '患者档案与过敏史' })
    expect(pages[1]).toMatchObject({ kind: 'RECORD', recordId: 'new', title: '日常病程记录（入院第2天）' })
    expect(pages[1].item?.record.emrCategory).toBe('INPATIENT')
    expect(pages[2]).toMatchObject({ kind: 'RECORD', recordId: 'old', title: '门诊复诊病历' })
    expect(pages[2].item?.record.emrCategory).toBe('OUTPATIENT')

    expect(buildEmrBookPages(null, [newer])).toEqual([])
    const onlyProfile = buildEmrBookPages(boxOf(), [])
    expect(onlyProfile).toHaveLength(1)
    expect(onlyProfile[0].kind).toBe('PROFILE')
  })

  it('clampEmrBookPage keeps page index in bounds and labels remain consistent', () => {
    expect(clampEmrBookPage(-5, 3)).toBe(0)
    expect(clampEmrBookPage(0, 3)).toBe(0)
    expect(clampEmrBookPage(2, 3)).toBe(2)
    expect(clampEmrBookPage(9, 3)).toBe(2)
    expect(clampEmrBookPage(4, 0)).toBe(0)
    expect(emrCategoryLabel('OUTPATIENT')).toBe('门诊病历')
    expect(recordStatusLabel('DRAFT')).toBe('草稿')
  })

  it('EmrRecordBook renders book shell, page turn animation, keyboard and allergy/profile/record pages', () => {
    const book = readFileSync(resolve(__dirname, '../components/emr/EmrRecordBook.vue'), 'utf8')
    const view = readFileSync(resolve(__dirname, '../views/EmrWorkbenchView.vue'), 'utf8')

    // 书本容器、页张、翻页方向动画、页码/目录
    expect(book).toContain('emr-book')
    expect(book).toContain('emr-book__page')
    expect(book).toMatch(/flip-next|flip-prev|book-turn/)
    expect(book).toContain('上一页')
    expect(book).toContain('下一页')
    expect(book).toContain('页')
    expect(book).toContain('目录')
    expect(book).toContain('pageIndex')
    expect(book).toContain('totalPages')

    // 键盘左右方向键翻页与可达性
    expect(book).toMatch(/ArrowLeft|@keydown\.left/)
    expect(book).toMatch(/ArrowRight|@keydown\.right/)
    expect(book).toContain('aria-live')
    expect(book).toContain('tabindex')

    // 档案/过敏页与病历页内容、门诊/住院标签、最近徽标、打开/编辑事件
    expect(book).toContain('allergyStatusLabel')
    expect(book).toContain('过敏史')
    expect(book).toContain('allergyProfile')
    expect(book).toContain('allergyError')
    expect(book).toContain('allergyLoading')
    expect(book).toContain('emrCategoryLabel')
    expect(book).toContain('recordStatusLabel')
    expect(book).toContain('最近')
    expect(book).toContain('sections')
    expect(book).toContain('open-record')
    expect(book).toContain('retry-allergy')
    expect(book).toContain('PROFILE')
    expect(book).toContain('RECORD')
    expect(book).not.toContain('storageUri')
    expect(book).not.toContain("baseURL: ''")
    expect(book.includes("from '@/api") || book.includes('from "@/api')).toBe(false)

    // 视图接入书本组件并维护当前页码/翻页事件
    expect(view).toContain('EmrRecordBook')
    expect(view).toContain(':pages="bookPages"')
    expect(view).toContain('bookPageIndex')
    expect(view).toMatch(/@open-record|@openRecord/)
    expect(view).toMatch(/@retry-allergy|@retryAllergy/)
    expect(view).toContain('buildEmrBookPages')
    expect(view).toContain('clampEmrBookPage')
  })
})
