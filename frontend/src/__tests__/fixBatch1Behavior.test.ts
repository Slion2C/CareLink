import { describe, expect, it } from 'vitest'
import { admissionFlow } from '../utils/admissionFlow'
import { qcDueLabel, qcDueState, sortQcRows, type QcRow } from '../composables/useQualityControl'
import { labelOf } from '../utils/labels'

function rowOf(partial: Partial<QcRow>): QcRow {
  return {
    encounterId: 'E1', inpatientNo: 'IP-1', patientId: '10001', wardId: 'W1',
    recordId: 'R1', recordNo: 'EMR-1', recordType: 'DAILY_COURSE', title: '日常病程',
    status: 'DRAFT', unresolvedConflicts: 0, version: 1, qcRevisionNotice: false,
    ...partial,
  }
}

describe('fix batch1', () => {
  it('rejected/cancelled admission steps stop at reached step, not all green', () => {
    const rejected = admissionFlow({
      status: 'REJECTED', createdAt: '2026-12-24T08:00:00Z',
      submittedAt: '2026-12-24T08:30:00Z', rejectedAt: '2026-12-24T08:55:00Z',
    })
    expect(rejected.active).toBe(2)
    expect(rejected.steps.map((s) => s.status)).toEqual(['finish', 'finish', 'error', 'wait', 'wait'])
    expect(rejected.steps[2].title).toBe('已拒收')
    expect(rejected.steps[2].time).toBe('2026-12-24T08:55:00Z')

    const cancelled = admissionFlow({
      status: 'CANCELLED', submittedAt: '2026-12-23T07:00:00Z',
      acceptedAt: '2026-12-23T07:20:00Z', cancelledAt: '2026-12-23T08:00:00Z',
    })
    expect(cancelled.active).toBe(3)
    expect(cancelled.steps[3].title).toBe('已取消')
    expect(cancelled.steps[4].status).toBe('wait')

    expect(admissionFlow({ status: 'ADMITTED' }).active).toBe(4)
    expect(admissionFlow({ status: 'DRAFT' }).active).toBe(0)
  })

  it('qc rows sort by status weight then dueAt, terminal sinks and never overdue', () => {
    const now = Date.parse('2026-12-25T08:00:00Z')
    const archived = rowOf({ recordId: 'ARCH', status: 'ARCHIVED', dueAt: '2026-12-24T08:00:00Z', qcStatus: 'OVERDUE' })
    const overdueLate = rowOf({ recordId: 'OVD-LATE', status: 'DRAFT', dueAt: '2026-12-25T02:00:00Z' })
    const overdueEarly = rowOf({ recordId: 'OVD-EARLY', status: 'DRAFT', dueAt: '2026-12-24T02:00:00Z' })
    const returned = rowOf({ recordId: 'RET', status: 'RETURNED_QC', reviewStage: 'RETURNED_QC', dueAt: '2026-12-26T08:00:00Z' })
    const pending = rowOf({ recordId: 'PEND', status: 'PENDING_SIGN', dueAt: '2026-12-25T10:00:00Z' })
    const sorted = sortQcRows([archived, pending, overdueLate, returned, overdueEarly], now)
    expect(sorted.map((r) => r.recordId)).toEqual(['RET', 'OVD-EARLY', 'OVD-LATE', 'PEND', 'ARCH'])
    expect(qcDueState(archived, now)).toBe('ON_TIME')
    expect(qcDueLabel(archived, now)).toBe('已归档')
  })

  it('record types have Chinese labels', () => {
    for (const type of ['DISCHARGE', 'SUMMARY', 'RESCUE', 'OPERATION', 'CONSULTATION', 'OUTPATIENT_INITIAL', 'OUTPATIENT_FOLLOWUP']) {
      expect(labelOf(type)).not.toBe('未知状态')
    }
    expect(labelOf('DISCHARGE')).toBe('出院小结')
  })
})
