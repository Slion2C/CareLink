import { emrSectionTitle, fmtDateTime } from '@/utils/labels'

export type EmrRecordIssueKind = 'OVERDUE' | 'WARNING' | 'CONFLICT' | 'PENDING_SIGN' | 'EMPTY_SECTIONS'

export interface EmrRecordIssue {
  kind: EmrRecordIssueKind
  severity: 'error' | 'warning' | 'info'
  title: string
  detail: string
}

interface ResolveEmrRecordIssueOptions {
  highlightPendingSign?: boolean
}

interface EmrRecordIssueItem {
  record: {
    recordId?: string
    recordNo?: string
    emrCategory?: string
    recordType?: string
    title?: string
    recordDate?: string
    recordSeq?: number
    reviewStage?: string
    status?: string | null
    qcStatus?: string | null
    dueRule?: string | null
    dueAt?: string | null
    version?: number
  }
  latestVersionNo?: number
  sections?: Array<{ code?: string | null; title?: string | null; content?: string | null }> | null
  unresolvedConflictCount?: number
  unresolvedConflictSummaries?: string[]
}

export function resolveEmrRecordIssues(
  item: EmrRecordIssueItem | null | undefined,
  options: ResolveEmrRecordIssueOptions = {},
): EmrRecordIssue[] {
  const record = item?.record
  if (!record) {
    return []
  }
  const issues: EmrRecordIssue[] = []
  const finalized = record.status === 'SIGNED' || record.status === 'ARCHIVED'

  if (!finalized && record.qcStatus === 'OVERDUE') {
    const dueRule = record.dueRule?.trim() || '超过文书书写时限'
    const dueAt = record.dueAt ? `（截止 ${fmtDateTime(record.dueAt)}）` : ''
    issues.push({
      kind: 'OVERDUE',
      severity: 'warning',
      title: '书写已超时',
      detail: `${dueRule}${dueAt}，请完善内容后完成签名`,
    })
  }

  if (!finalized && record.qcStatus === 'WARNING') {
    const dueRule = record.dueRule?.trim() || '接近文书书写时限'
    const dueAt = record.dueAt ? `（截止 ${fmtDateTime(record.dueAt)}）` : ''
    issues.push({
      kind: 'WARNING',
      severity: 'warning',
      title: '即将超时',
      detail: `${dueRule}${dueAt}，请尽快完善并完成签名`,
    })
  }

  const conflictCount = item.unresolvedConflictCount ?? 0
  if (conflictCount > 0) {
    const summaries = (item.unresolvedConflictSummaries ?? [])
      .map((summary) => summary.trim())
      .filter(Boolean)
    const prefix = summaries.length > 0
      ? summaries.join('；')
      : `病历存在 ${conflictCount} 条未解决冲突`
    issues.push({
      kind: 'CONFLICT',
      severity: 'error',
      title: `未解决冲突（${conflictCount} 条）`,
      detail: `${prefix}，请打开病历并在下方「冲突」页签处理后方可签名`,
    })
  }

  if (!finalized && record.status === 'PENDING_SIGN' && options.highlightPendingSign) {
    issues.push({
      kind: 'PENDING_SIGN',
      severity: 'info',
      title: '待上级医师审签',
      detail: '病历已提交审核，请核对内容后完成签名',
    })
  }

  if (!finalized) {
    const emptyTitles = (item.sections ?? [])
      .filter((section) => !section.content?.trim())
      .map((section) => emrSectionTitle(section))
      .filter(Boolean)
    if (emptyTitles.length > 0) {
      issues.push({
        kind: 'EMPTY_SECTIONS',
        severity: 'warning',
        title: '待补充章节',
        detail: `${emptyTitles.join('、')} 尚未填写，请打开病历补充完整`,
      })
    }
  }

  return issues
}
