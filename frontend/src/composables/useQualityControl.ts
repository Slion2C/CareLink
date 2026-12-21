import { ref } from 'vue'
import { fetchEncounters } from '../api/encounters'
import { fetchWards } from '../api/config'
import { fetchEmrConflicts, fetchInpatientRecords, qcReturnEmr } from '../api/emr'
import { safeMessage, toErrorMessage } from './clinicalAsync'
import { visibleWards } from './useNursing'
import { useAuthStore } from '../stores/auth'
import { emptyWriteKey, resetWriteKey, stableWriteKey, type WriteKeyBag } from '../utils/stableWriteKey'

export interface QcRow {
  encounterId: string
  inpatientNo: string
  patientId: string
  wardId: string
  recordId: string
  recordNo: string
  recordType: string
  title: string
  status: string
  unresolvedConflicts: number
  version: number
  qcRevisionNotice: boolean
}

export interface QcFilter {
  status: string
  keyword: string
  onlyConflicts: boolean
}

export function filterQcRows(rows: readonly QcRow[], query: QcFilter): QcRow[] {
  const keyword = query.keyword.trim().toLowerCase()
  return rows.filter((row) => {
    if (query.status && row.status !== query.status) {
      return false
    }
    if (query.onlyConflicts && row.unresolvedConflicts <= 0) {
      return false
    }
    if (!keyword) {
      return true
    }
    return [row.inpatientNo, row.patientId, row.recordNo, row.title, row.recordType]
      .some((value) => value.toLowerCase().includes(keyword))
  })
}

export function qcReturnBlockedReason(reason: string): string {
  return reason.trim() ? '' : '请填写退回原因'
}

export function qcMatchLabel(count: number): string {
  return `当前匹配 ${count} 条`
}

export function qcKpis(rows: readonly QcRow[]) {
  return {
    total: rows.length,
    pendingSign: rows.filter((row) => row.status === 'PENDING_SIGN').length,
    returned: rows.filter((row) => row.status === 'RETURNED_QC').length,
    unresolved: rows.reduce((sum, row) => sum + row.unresolvedConflicts, 0),
    archived: rows.filter((row) => row.status === 'ARCHIVED').length,
  }
}

export function useQualityControl() {
  const auth = useAuthStore()
  const rows = ref<QcRow[]>([])
  const loading = ref(false)
  const errorMessage = ref('')
  const notice = ref('')
  const returnBag: WriteKeyBag = emptyWriteKey()

  async function reload(options?: { keepNotice?: boolean }) {
    loading.value = true
    errorMessage.value = ''
    if (!options?.keepNotice) {
      notice.value = ''
    }
    try {
      const wards = visibleWards(await fetchWards({ status: 'ACTIVE' }), auth.wardIds)
      const collected: QcRow[] = []
      for (const ward of wards) {
        const page = await fetchEncounters({ wardId: ward.wardId, status: 'IN_HOSPITAL', page: 1, size: 50 })
        for (const encounter of page.items) {
          const records = await fetchInpatientRecords(encounter.encounterId, 1, 50)
          for (const record of records.items) {
            const conflicts = await fetchEmrConflicts(record.recordId)
            collected.push({
              encounterId: encounter.encounterId,
              inpatientNo: encounter.inpatientNo,
              patientId: encounter.patientId,
              wardId: encounter.wardId ?? ward.wardId,
              recordId: record.recordId,
              recordNo: record.recordNo,
              recordType: record.recordType,
              title: record.title,
              status: record.status,
              unresolvedConflicts: conflicts.filter((item) => !item.resolved).length,
              version: record.version,
              qcRevisionNotice: record.qcRevisionNotice,
            })
          }
        }
      }
      rows.value = collected
    } catch (error) {
      errorMessage.value = toErrorMessage(error, '质控列表加载失败')
      safeMessage('error', errorMessage.value)
    } finally {
      loading.value = false
    }
  }

  async function returnRecord(row: QcRow, reason: string) {
    const blocked = qcReturnBlockedReason(reason)
    if (blocked) {
      errorMessage.value = blocked
      safeMessage('warning', blocked)
      return null
    }
    const trimmed = reason.trim()
    const key = stableWriteKey(returnBag, { recordId: row.recordId, version: row.version, reason: trimmed })
    try {
      const updated = await qcReturnEmr(row.recordId, {
        reason: trimmed,
        version: row.version,
        expectedStatus: row.status,
      }, key)
      resetWriteKey(returnBag)
      errorMessage.value = ''
      await reload({ keepNotice: true })
      notice.value = updated.qcRevisionNotice
        ? '已质控退回。旧归档标记为 SUPERSEDED，对外透出 qcRevisionNotice。'
        : '已质控退回。旧归档将标记为 SUPERSEDED。'
      return updated
    } catch (error) {
      errorMessage.value = toErrorMessage(error, '质控退回失败')
      safeMessage('error', errorMessage.value)
      return null
    }
  }

  return { rows, loading, errorMessage, notice, reload, returnRecord }
}
