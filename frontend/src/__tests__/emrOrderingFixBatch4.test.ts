import { describe, expect, it } from 'vitest'
import {
  compareEmrRecordOrder,
  sortEmrRecords,
  sortEmrTimelineItems,
} from '../components/emr/emrPatientTimeline'
import { normalizeConsultationHistory } from '../components/consultation/consultationHistory'
import type { EmrRecord, EmrTimelineItem } from '../api/emr'

/**
 * 第四批：病历列表/问诊历史与病历书同序
 * recordDate 降序 → 同日临床权重降序 → recordSeq 降序 → createdAt 降序 → 编号降序。
 */
function record(partial: Partial<EmrRecord> & { recordId: string }): EmrRecord {
  return {
    recordNo: `EMR-${partial.recordId}`,
    emrCategory: 'INPATIENT',
    encounterId: '1',
    registrationId: null,
    patientId: '10001',
    recordType: 'DAILY_COURSE',
    title: '病历',
    recordDate: '2026-12-25',
    recordSeq: 1,
    templateId: '1',
    templateVersion: '1',
    authorDoctorId: '1',
    departmentId: '1',
    status: 'SIGNED',
    reviewStage: 'NONE',
    dueRule: null,
    dueAt: null,
    qcStatus: null,
    qcReturnReason: null,
    qcRevisionNotice: false,
    currentVersionId: '1',
    creationSource: 'MANUAL',
    signedAt: null,
    signedBy: null,
    archivedAt: null,
    version: 1,
    createdAt: '2026-12-25T01:00:00Z',
    ...partial,
  }
}

describe('emr ordering fix batch4', () => {
  it('sortEmrRecords: 同日出院>日常>入院，补记旧病历不因创建时间新跳最前', () => {
    const rows = [
      record({ recordId: '99', recordDate: '2026-12-22', createdAt: '2026-12-27T01:00:00Z' }),
      record({ recordId: '1', recordType: 'ADMISSION', recordSeq: 5, createdAt: '2026-12-25T06:00:00Z' }),
      record({ recordId: '3', recordType: 'DISCHARGE', createdAt: '2026-12-25T01:00:00Z' }),
      record({ recordId: '5', recordType: 'WARD_ROUND', recordSeq: 2 }),
      record({ recordId: '6', recordType: 'DAILY_COURSE', recordSeq: 1 }),
    ]
    expect(sortEmrRecords(rows).map((row) => row.recordId)).toEqual(['3', '5', '6', '1', '99'])
  })

  it('病历列表与病历书顺序一致（同一比较器）', () => {
    const rows = [
      record({ recordId: '1', recordType: 'ADMISSION' }),
      record({ recordId: '2', recordType: 'DISCHARGE' }),
      record({ recordId: '3', recordType: 'RESCUE' }),
      record({ recordId: '4', recordDate: '2026-12-24', recordType: 'DISCHARGE' }),
    ]
    const items: EmrTimelineItem[] = rows.map((row) => ({
      record: row,
      latestVersionNo: 1,
      sections: [],
    }))
    expect(sortEmrRecords(rows).map((row) => row.recordId))
      .toEqual(sortEmrTimelineItems(items).map((item) => item.record.recordId))
    expect(compareEmrRecordOrder(rows[1], rows[0])).toBeLessThan(0)
  })

  it('问诊历史同日按临床权重排（出院在入院前），不只按日期/原始顺序', () => {
    const history = normalizeConsultationHistory({
      items: [
        { recordId: '1', recordDate: '2026-12-25', recordType: 'ADMISSION', recordSeq: 3, summary: '入院' },
        { recordId: '2', recordDate: '2026-12-25', recordType: 'OUTPATIENT_INITIAL', summary: '初诊' },
        { recordId: '3', recordDate: '2026-12-25', recordType: 'DISCHARGE', recordSeq: 1, summary: '出院' },
        { recordId: '4', recordDate: '2026-12-24', recordType: 'DISCHARGE', summary: '旧出院' },
      ],
    })
    expect(history.map((row) => row.recordId)).toEqual(['3', '1', '2', '4'])
  })
})
