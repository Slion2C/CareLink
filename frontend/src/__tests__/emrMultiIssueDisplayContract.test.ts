import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { resolveEmrRecordIssues } from '../components/emr/emrRecordIssues'
import type { EmrRecord, EmrSection, EmrTimelineItem } from '../api/emr'

const SRC_ROOT = resolve(__dirname, '..')

function makeRecord(overrides: Partial<EmrRecord> = {}): EmrRecord {
  return {
    recordId: 'r-1',
    recordNo: 'EMR-1',
    emrCategory: 'INPATIENT',
    encounterId: 'e-1',
    registrationId: null,
    patientId: '10004',
    recordType: 'DAILY_COURSE',
    title: '日常病程记录',
    recordDate: '2026-12-24',
    recordSeq: 1,
    templateId: 'TPL_FIRST_COURSE',
    templateVersion: '1.0',
    authorDoctorId: '3001',
    departmentId: '101',
    status: 'DRAFT',
    reviewStage: 'RESIDENT_DRAFT',
    dueRule: '日常24小时内完成',
    dueAt: '2026-12-25T07:00:00Z',
    qcStatus: 'OVERDUE',
    qcReturnReason: null,
    qcRevisionNotice: false,
    currentVersionId: 'v-1',
    creationSource: 'MANUAL',
    signedAt: null,
    signedBy: null,
    archivedAt: null,
    version: 1,
    createdAt: '2026-12-24T07:00:00Z',
    ...overrides,
  }
}

describe('EMR 多问题分条明示契约', () => {
  it('同一病历同时存在超时、未解决冲突与待补充章节时，分别产出独立问题项', () => {
    const sections: EmrSection[] = [
      { code: 'chiefComplaint', title: '病情变化', content: '胸痛缓解' },
      { code: 'auxiliaryExam', title: '辅助检查与诊断依据', content: '' },
    ]
    const item: EmrTimelineItem = {
      record: makeRecord({ status: 'DRAFT', qcStatus: 'OVERDUE' }),
      latestVersionNo: 1,
      sections,
      unresolvedConflictCount: 1,
      unresolvedConflictSummaries: ['初步诊断：正文「急性心肌梗死」与「非ST段抬高型急性冠脉综合征」不一致'],
    }
    const issues = resolveEmrRecordIssues(item, { highlightPendingSign: false })
    const kinds = issues.map((issue) => issue.kind)
    expect(kinds).toContain('OVERDUE')
    expect(kinds).toContain('CONFLICT')
    expect(kinds).toContain('EMPTY_SECTIONS')

    const overdue = issues.find((issue) => issue.kind === 'OVERDUE')
    const conflict = issues.find((issue) => issue.kind === 'CONFLICT')
    const empty = issues.find((issue) => issue.kind === 'EMPTY_SECTIONS')
    expect(overdue?.title).toContain('书写已超时')
    expect(overdue?.detail).toContain('日常24小时内完成')
    expect(conflict?.title).toContain('未解决冲突')
    expect(conflict?.detail).toContain('急性心肌梗死')
    expect(empty?.title).toContain('待补充章节')
    expect(empty?.detail).toContain('辅助检查与诊断依据')
  })

  it('已签名/已归档后消除超时与待审签问题；无审签权限时不产出待审签文案', () => {
    const finalizedItem: EmrTimelineItem = {
      record: makeRecord({ status: 'SIGNED', qcStatus: 'OVERDUE' }),
      latestVersionNo: 2,
      sections: [{ code: 'chiefComplaint', title: '病情变化', content: '稳定' }],
      unresolvedConflictCount: 0,
      unresolvedConflictSummaries: [],
    }
    expect(resolveEmrRecordIssues(finalizedItem, { highlightPendingSign: true })).toHaveLength(0)

    const pendingItem: EmrTimelineItem = {
      record: makeRecord({ status: 'PENDING_SIGN', qcStatus: 'ON_TIME' }),
      latestVersionNo: 1,
      sections: [{ code: 'chiefComplaint', title: '病情变化', content: '稳定' }],
      unresolvedConflictCount: 0,
      unresolvedConflictSummaries: [],
    }
    expect(resolveEmrRecordIssues(pendingItem, { highlightPendingSign: false })).toHaveLength(0)
    const signIssues = resolveEmrRecordIssues(pendingItem, { highlightPendingSign: true })
    expect(signIssues.map((issue) => issue.kind)).toEqual(['PENDING_SIGN'])
  })

  it('EmrRecordBook 与 EmrWorkbenchMain 均渲染分条问题区且保持 ≤500 行', () => {
    const bookSrc = readFileSync(resolve(SRC_ROOT, 'components/emr/EmrRecordBook.vue'), 'utf8')
    expect(bookSrc).toContain('emr-book__issues')
    expect(bookSrc).toContain('currentRecordIssues')
    expect(bookSrc).toContain('emr-book__qc-return-alert')
    expect(bookSrc.split(/\r?\n/).length).toBeLessThanOrEqual(500)

    const mainSrc = readFileSync(resolve(SRC_ROOT, 'components/emr/EmrWorkbenchMain.vue'), 'utf8')
    expect(mainSrc).toContain('emr-editor__issues')
    expect(mainSrc).toContain('editor.unresolvedCount.value > 0')
    expect(mainSrc.split(/\r?\n/).length).toBeLessThanOrEqual(500)
  })
})
