export interface ConsultationHistoryRecord {
  recordId: string
  recordDate: string | null
  recordType: string | null
  title: string | null
  status: string | null
  summary: string
  visitOrder?: number | null
  recencyRank?: number | null
}

function stringOrNull(value: unknown): string | null {
  if (typeof value !== 'string') {
    return null
  }
  const trimmed = value.trim()
  return trimmed ? trimmed : null
}

function requiredId(value: unknown): string {
  if (typeof value === 'string') {
    return value.trim()
  }
  if (typeof value === 'number' && Number.isFinite(value)) {
    return String(value).trim()
  }
  return ''
}

function numberOrNull(value: unknown): number | null {
  return typeof value === 'number' && Number.isFinite(value) ? value : null
}

function summaryOf(item: Record<string, unknown>): string {
  const excerpt = typeof item.excerpt === 'string' ? item.excerpt.trim() : ''
  if (excerpt) {
    return excerpt
  }
  return typeof item.summary === 'string' ? item.summary.trim() : ''
}

export function normalizeConsultationHistory(payload: unknown): ConsultationHistoryRecord[] {
  if (!payload || typeof payload !== 'object' || Array.isArray(payload)) {
    return []
  }
  const source = payload as Record<string, unknown>
  const sources = Array.isArray(source.sources) ? source.sources : []
  const items = Array.isArray(source.items) ? source.items : []
  const rawList = sources.length > 0 ? sources : items
  if (!rawList.length) {
    return []
  }

  const seen = new Set<string>()
  const collected: Array<{ record: ConsultationHistoryRecord; index: number }> = []
  rawList.forEach((raw, index) => {
    if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
      return
    }
    const item = raw as Record<string, unknown>
    const recordId = requiredId(item.recordId)
    if (!recordId || seen.has(recordId)) {
      return
    }
    seen.add(recordId)
    const recordDate = stringOrNull(item.recordDate)
    const recordType = stringOrNull(item.recordType)
    const status = stringOrNull(item.status)
    const explicitTitle = stringOrNull(item.title)
    const title = explicitTitle || recordType || '历史病历'
    collected.push({
      index,
      record: {
        recordId,
        recordDate,
        recordType,
        title,
        status,
        summary: summaryOf(item),
        visitOrder: numberOrNull(item.visitOrder),
        recencyRank: numberOrNull(item.recencyRank),
      },
    })
  })

  collected.sort((left, right) => {
    const dateLeft = left.record.recordDate
    const dateRight = right.record.recordDate
    if (dateLeft && dateRight && dateLeft !== dateRight) {
      return dateRight.localeCompare(dateLeft)
    }
    if (dateLeft && !dateRight) {
      return -1
    }
    if (!dateLeft && dateRight) {
      return 1
    }
    const rankLeft = left.record.recencyRank
    const rankRight = right.record.recencyRank
    if (rankLeft != null && rankRight != null && rankLeft !== rankRight) {
      return rankLeft - rankRight
    }
    return left.index - right.index
  })

  return collected.map((entry) => entry.record)
}
