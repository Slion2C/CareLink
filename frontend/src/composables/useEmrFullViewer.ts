import { computed, ref } from 'vue'
import {
  fetchEmrEvidence,
  fetchEmrRecord,
  fetchEmrVersions,
  type EmrEvidence,
  type EmrRecord,
  type EmrVersion,
} from '../api/emr'
import {
  asyncScopeAllows,
  createAsyncScope,
  disposeAsyncScope,
  nextAsyncToken,
  toErrorMessage,
} from './clinicalAsync'

/**
 * 按需懒加载完整病历查看器：初始化零请求，仅在显式 openRecord 时并发拉取 F-02/F-05/F-08。
 * 独立 AsyncScope 保证关闭/切换患者后迟到响应不会污染当前抽屉。
 */
export function useEmrFullViewer() {
  const open = ref(false)
  const recordId = ref('')
  const loading = ref(false)
  const errorMessage = ref('')
  const record = ref<EmrRecord | null>(null)
  const versions = ref<EmrVersion[]>([])
  const selectedVersionNo = ref<number | null>(null)
  const evidences = ref<EmrEvidence[]>([])
  const evidenceWarning = ref('')
  const scope = createAsyncScope()
  let cancelPending: (() => void) | null = null

  const selectedVersion = computed<EmrVersion | null>(() => {
    if (!versions.value.length) {
      return null
    }
    if (selectedVersionNo.value != null) {
      const matched = versions.value.find((item) => item.versionNo === selectedVersionNo.value)
      if (matched) {
        return matched
      }
    }
    return [...versions.value].sort((left, right) => right.versionNo - left.versionNo)[0] ?? null
  })

  function clearState() {
    loading.value = false
    open.value = false
    recordId.value = ''
    record.value = null
    versions.value = []
    selectedVersionNo.value = null
    evidences.value = []
    errorMessage.value = ''
    evidenceWarning.value = ''
  }

  function cancelInFlight() {
    if (cancelPending) {
      const cancel = cancelPending
      cancelPending = null
      cancel()
    }
  }

  function invalidate() {
    cancelInFlight()
    nextAsyncToken(scope)
    clearState()
  }

  async function openRecord(id: string) {
    const cleanId = (id ?? '').trim()
    if (!cleanId) {
      invalidate()
      return
    }
    cancelInFlight()
    const token = nextAsyncToken(scope)
    open.value = true
    recordId.value = cleanId
    loading.value = true
    errorMessage.value = ''
    evidenceWarning.value = ''
    record.value = null
    versions.value = []
    selectedVersionNo.value = null
    evidences.value = []

    let cancelled = false
    let resolveCancel: () => void = () => undefined
    const cancelPromise = new Promise<void>((resolve) => {
      resolveCancel = resolve
    })
    const cancelFn = () => {
      cancelled = true
      resolveCancel()
    }
    cancelPending = cancelFn
    const inFlight = Promise.allSettled([
      fetchEmrRecord(cleanId),
      fetchEmrVersions(cleanId),
      fetchEmrEvidence(cleanId),
    ])
    await Promise.race([inFlight, cancelPromise])
    if (cancelPending === cancelFn) {
      cancelPending = null
    }
    if (cancelled || !asyncScopeAllows(scope, token, true)) {
      return
    }
    const [recordResult, versionsResult, evidenceResult] = await inFlight
    if (recordResult.status === 'rejected') {
      errorMessage.value = toErrorMessage(recordResult.reason, '完整病历加载失败')
    } else {
      record.value = recordResult.value
    }
    if (versionsResult.status === 'rejected') {
      versions.value = []
      if (!errorMessage.value) {
        errorMessage.value = toErrorMessage(versionsResult.reason, '病历版本加载失败')
      }
    } else {
      versions.value = Array.isArray(versionsResult.value) ? versionsResult.value : []
      const currentId = record.value?.currentVersionId
      const matchingCurrent = currentId
        ? versions.value.find((item) => item.versionId === currentId)
        : null
      const latest = [...versions.value].sort((left, right) => right.versionNo - left.versionNo)[0]
      selectedVersionNo.value = matchingCurrent?.versionNo ?? latest?.versionNo ?? null
    }
    if (evidenceResult.status === 'rejected') {
      evidences.value = []
      evidenceWarning.value = toErrorMessage(evidenceResult.reason, 'AI 证据链加载失败，病历正文不受影响')
    } else {
      evidences.value = Array.isArray(evidenceResult.value) ? evidenceResult.value : []
    }
    loading.value = false
  }

  function selectVersion(versionNo: number) {
    selectedVersionNo.value = versionNo
  }

  function close() {
    invalidate()
  }

  function reset() {
    invalidate()
  }

  function dispose() {
    cancelInFlight()
    disposeAsyncScope(scope)
    clearState()
  }

  return {
    open,
    recordId,
    loading,
    errorMessage,
    record,
    versions,
    selectedVersionNo,
    selectedVersion,
    evidences,
    evidenceWarning,
    openRecord,
    selectVersion,
    close,
    reset,
    dispose,
  }
}

export type EmrFullViewer = ReturnType<typeof useEmrFullViewer>
