import { computed, getCurrentInstance, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import * as emrApi from '../api/emr'
import type { EmrRecord, EmrSection } from '../api/emr'
import { fetchEncounters } from '../api/encounters'
import { proposeEmrArchiveTool } from '../api/ai'
import { ApiError } from '../api/client'
import {
  asyncScopeAllows,
  bindArchiveToken,
  clearArchiveBinding,
  createAsyncScope,
  disposeAsyncScope,
  nextAsyncToken,
  safeMessage,
  toErrorMessage,
  type ArchiveBinding,
} from './clinicalAsync'
import { rolePermissions, type RolePermissionFlags } from './useRolePermissions'
import { useAuthStore } from '../stores/auth'
import { useEmrEditorStore } from '../stores/emrEditor'
import { getActiveClinicalCache } from '../stores/clinicalCache'
import { emptyWriteKey, resetWriteKey, stableWriteKey, type WriteKeyBag } from '../utils/stableWriteKey'
import type { WorkstationMode } from '../types/api'
import { sortEmrRecords } from '../components/emr/emrPatientTimeline'

export { templatesForConsultationTrack } from './clinicalAsync'

export function lockedEmrTrack(
  workspace: WorkstationMode | null | undefined,
): 'INPATIENT' | 'OUTPATIENT' | null {
  if (workspace === 'OUTPATIENT') return 'OUTPATIENT'
  if (workspace === 'INPATIENT') return 'INPATIENT'
  return null
}

export interface EmrActionVisibility {
  canSaveDraft: boolean
  canValidate: boolean
  canSubmitReview: boolean
  canWithdrawReview: boolean
  canSign: boolean
  canArchive: boolean
  canAmend: boolean
  canExport: boolean
  canQcReturn: boolean
}

export function emrActionVisibility(
  flags: RolePermissionFlags,
  record: EmrRecord,
  unresolvedConflictCount: number,
): EmrActionVisibility {
  const draft = record.status === 'DRAFT' || record.status === 'RETURNED_QC'
  const pendingSign = record.status === 'PENDING_SIGN'
  const signed = record.status === 'SIGNED'
  const archived = record.status === 'ARCHIVED'
  const outpatient = record.emrCategory === 'OUTPATIENT'
  const canSignRole = outpatient ? flags.canSignOutpatientEmr : flags.canSignInpatientEmr
  const canArchiveRole = outpatient ? flags.canArchiveOutpatientEmr : flags.canArchiveInpatientEmr
  return {
    canSaveDraft: draft && flags.canEditEmr,
    canValidate: draft && flags.canEditEmr,
    canSubmitReview: draft && flags.canEditEmr,
    canWithdrawReview: pendingSign && flags.canEditEmr,
    canSign: (draft || pendingSign) && unresolvedConflictCount <= 0 && canSignRole,
    canArchive: signed && canArchiveRole,
    canAmend: (signed || archived) && flags.canEditEmr,
    canExport: signed || archived,
    canQcReturn: (signed || archived) && flags.canQcReturnEmr,
  }
}

export function emrAuthorActionsVisible(flags: Pick<RolePermissionFlags, 'canEditEmr' | 'canUseAiAssistant'>): {
  create: boolean
  ai: boolean
} {
  return { create: flags.canEditEmr, ai: flags.canUseAiAssistant }
}

export function archiveTokenAligned(boundType: string, selectedType: string, confirmationId: string): boolean {
  return boundType.length > 0 && boundType === selectedType && confirmationId.trim().length > 0
}

export interface DownloadHost {
  createElement(tag: 'a'): { href: string; download: string; click(): void; remove(): void }
  body: { appendChild(node: unknown): void; removeChild(node: unknown): void }
}

export function mountAndClickDownload(
  host: DownloadHost,
  url: string,
  fileName: string,
  revoke: (objectUrl: string) => void,
): void {
  const link = host.createElement('a')
  link.href = url
  link.download = fileName
  host.body.appendChild(link)
  try {
    link.click()
  } finally {
    link.remove()
    setTimeout(() => revoke(url), 0)
  }
}

function browserDownloadHost(): DownloadHost {
  return {
    createElement(tag) {
      return document.createElement(tag)
    },
    body: {
      appendChild(node) {
        document.body.appendChild(node as Node)
      },
      removeChild(node) {
        document.body.removeChild(node as Node)
      },
    },
  }
}

const DIRECT_CLINICAL_EVIDENCE_SOURCES = new Set([
  'DOCTOR_INPUT',
  'CONSULTATION',
  'EXAM_REPORT',
  'LAB_RESULT',
  'ORDER',
  'PRESCRIPTION',
  'VITAL_SIGN',
  'NURSING_RECORD',
])

export function evidenceRequiresRagVersion(sourceType?: string | null): boolean {
  const normalized = (sourceType ?? '').trim().toUpperCase()
  if (!normalized) {
    return true
  }
  return !DIRECT_CLINICAL_EVIDENCE_SOURCES.has(normalized)
}

export function evidenceVersionTag(item: {
  sourceType?: string | null
  ragDocVersion?: string | null
}): { label: string; tone: 'success' | 'info' | 'warning' } {
  if (item.ragDocVersion) {
    return { label: item.ragDocVersion, tone: 'success' }
  }
  if (!evidenceRequiresRagVersion(item.sourceType)) {
    return { label: '本院实时记录', tone: 'info' }
  }
  return { label: '未锁定', tone: 'warning' }
}

export function evidenceDegraded(
  items: { sourceType?: string | null; supportStatus?: string | null; ragDocVersion?: string | null }[],
): boolean {
  if (items.length === 0) {
    return true
  }
  const degradedStatuses = new Set(['MISSING', 'CONFLICTED', 'NOT_FOUND', 'CONFLICT', 'UNSUPPORTED'])
  return items.some((item) =>
    degradedStatuses.has(item.supportStatus ?? '')
    || (evidenceRequiresRagVersion(item.sourceType) && !item.ragDocVersion))
}

export function useEmrEditor() {
  const route = useRoute()
  const auth = useAuthStore()
  const store = useEmrEditorStore()
  const flags = computed(() => rolePermissions(auth.roles))
  const lockedTrack = computed<'INPATIENT' | 'OUTPATIENT' | null>(() =>
    lockedEmrTrack(auth.workspace))
  if (lockedTrack.value && store.category !== lockedTrack.value) {
    store.setCategory(lockedTrack.value)
  }
  const saveBag: WriteKeyBag = emptyWriteKey()
  const actionBag: WriteKeyBag = emptyWriteKey()
  const proposeBag: WriteKeyBag = emptyWriteKey()
  const archiveBag: WriteKeyBag = emptyWriteKey()
  const exportBag: WriteKeyBag = emptyWriteKey()
  const conflictBag: WriteKeyBag = emptyWriteKey()

  const unresolvedCount = computed(() => store.conflicts.filter((item) => !item.resolved).length)
  const visibility = computed(() => (
    store.current ? emrActionVisibility(flags.value, store.current, unresolvedCount.value) : null
  ))

  const archiveType = ref<'PDF' | 'JSON'>('PDF')
  const confirmationId = ref('')
  const toolCallId = ref('')
  const boundArchiveType = ref<'' | 'PDF' | 'JSON'>('')
  const signOverrideOpen = ref(false)
  const signOverrideWarnings = ref<string[]>([])
  const signOverrideReason = ref('')
  const signOverrideAttestation = ref('')
  const templates = ref<emrApi.EmrTemplate[]>([])
  const loads = createAsyncScope()
  let archiveSeq = 0
  let listEpoch = 0

  interface WriteSnapshot {
    token: number
    recordId: string
    category: 'INPATIENT' | 'OUTPATIENT'
    encounterId: string
    registrationId: string
  }

  function captureWrite(recordId: string): WriteSnapshot {
    return {
      token: loads.seq,
      recordId,
      category: store.category,
      encounterId: store.encounterId,
      registrationId: store.registrationId,
    }
  }

  function writeAlive(snapshot: WriteSnapshot): boolean {
    return asyncScopeAllows(
      loads,
      snapshot.token,
      store.category === snapshot.category
        && store.encounterId === snapshot.encounterId
        && store.registrationId === snapshot.registrationId
        && store.current?.recordId === snapshot.recordId,
    )
  }

  function report(error: unknown, fallback: string) {
    const message = toErrorMessage(error, fallback)
    store.errorMessage = message
    safeMessage('error', message)
  }

  function readBinding(): ArchiveBinding {
    return {
      archiveType: archiveType.value,
      boundType: boundArchiveType.value,
      confirmationId: confirmationId.value,
      toolCallId: toolCallId.value,
    }
  }

  function writeBinding(next: ArchiveBinding) {
    archiveType.value = next.archiveType
    boundArchiveType.value = next.boundType
    confirmationId.value = next.confirmationId
    toolCallId.value = next.toolCallId
  }

  function scopeId(): string {
    return store.category === 'OUTPATIENT' ? store.registrationId : store.encounterId
  }

  function dropArchiveBinding() {
    archiveSeq += 1
    clearArchiveToken()
  }

  function closeSignOverride() {
    signOverrideOpen.value = false
    signOverrideWarnings.value = []
    signOverrideReason.value = ''
    signOverrideAttestation.value = ''
  }

  function invalidateLoads() {
    nextAsyncToken(loads)
    dropArchiveBinding()
    closeSignOverride()
  }

  function placeMatches(snapshot: Pick<WriteSnapshot, 'category' | 'encounterId' | 'registrationId'>): boolean {
    return loads.disposed === false
      && store.category === snapshot.category
      && store.encounterId === snapshot.encounterId
      && store.registrationId === snapshot.registrationId
  }

  function applyQuery() {
    const queryTrack = route.query.category === 'OUTPATIENT' ? 'OUTPATIENT' : 'INPATIENT'
    const next = lockedTrack.value ?? queryTrack
    if (store.category !== next) {
      store.setCategory(next)
    }
    if (next === 'INPATIENT') {
      store.encounterId = typeof route.query.encounterId === 'string' ? route.query.encounterId : ''
      store.registrationId = ''
    } else {
      store.registrationId = typeof route.query.registrationId === 'string' ? route.query.registrationId : ''
      store.encounterId = ''
    }
  }

  async function loadTemplates(recordType?: string) {
    try {
      const cache = getActiveClinicalCache()
      templates.value = cache
        ? await cache.getEmrTemplates({ recordType })
        : await emrApi.fetchEmrTemplates(recordType)
    } catch (error) {
      report(error, '病历模板加载失败')
    }
  }

  function needsEncounterContext(): boolean {
    return store.category === 'INPATIENT'
      && store.encounterId.trim() === ''
      && lockedTrack.value !== 'OUTPATIENT'
  }

  async function ensureEncounterContext(): Promise<void> {
    if (!needsEncounterContext()) {
      return
    }
    try {
      const page = await fetchEncounters({ status: 'IN_HOSPITAL', page: 1, size: 50 })
      const items = page?.items ?? []
      const chosen = items.find((item) => /-1001$/.test(item.inpatientNo ?? '')) ?? items[0]
      if (chosen && needsEncounterContext()) {
        store.encounterId = chosen.encounterId
      }
    } catch {
      // 自动选中在院患者失败不阻断病历页加载，保持原有上下文不变
    }
  }

  async function loadRecords(): Promise<boolean> {
    const token = nextAsyncToken(loads)
    const listToken = ++listEpoch
    const track = lockedTrack.value ?? store.category
    const id = scopeId()
    const requestAlive = () => asyncScopeAllows(loads, token, store.category === track && scopeId() === id)
    const finishedHere = () => loads.disposed === false
      && listToken === listEpoch
      && store.category === track
      && scopeId() === id
    store.loading = true
    store.errorMessage = ''
    try {
      const page = track === 'OUTPATIENT'
        ? await emrApi.fetchOutpatientRecords(id)
        : await emrApi.fetchInpatientRecords(id)
      if (!requestAlive()) {
        return false
      }
      store.records = sortEmrRecords(page.items)
      const wanted = typeof route.query.recordId === 'string' ? route.query.recordId : store.current?.recordId
      const match = store.records.find((item) => item.recordId === wanted) ?? store.records[0]
      if (match) {
        await openRecord(match.recordId)
      } else if (requestAlive()) {
        store.resetDetail()
      }
      return finishedHere()
    } catch (error) {
      if (requestAlive()) {
        report(error, '病历列表加载失败')
      }
      return false
    } finally {
      if (listToken === listEpoch) {
        store.loading = false
      }
    }
  }

  async function openRecord(recordId: string) {
    store.errorMessage = ''
    const token = nextAsyncToken(loads)
    if (store.current?.recordId && store.current.recordId !== recordId) {
      dropArchiveBinding()
      closeSignOverride()
    }
    const startedCategory = store.category
    const startedEncounterId = store.encounterId
    const startedRegistrationId = store.registrationId
    const alive = () => asyncScopeAllows(
      loads,
      token,
      store.category === startedCategory
        && store.encounterId === startedEncounterId
        && store.registrationId === startedRegistrationId,
    )
    try {
      const record = await emrApi.fetchEmrRecord(recordId)
      if (!alive()) {
        return
      }
      const versions = await emrApi.fetchEmrVersions(recordId)
      if (!alive()) {
        return
      }
      const conflicts = await emrApi.fetchEmrConflicts(recordId)
      if (!alive()) {
        return
      }
      const latest = versions[versions.length - 1]
      const evidence = await emrApi.fetchEmrEvidence(recordId, latest?.versionNo)
      if (!alive()) {
        return
      }
      const track = record.emrCategory === 'OUTPATIENT' ? 'OUTPATIENT' : 'INPATIENT'
      if (lockedTrack.value && track !== lockedTrack.value) {
        report(new Error('当前工作站与病历轨道不一致'), '病历详情加载失败')
        return
      }
      store.adoptTrack(track)
      if (track === 'INPATIENT') {
        store.encounterId = record.encounterId ?? store.encounterId
      } else {
        store.registrationId = record.registrationId ?? store.registrationId
      }
      if (!asyncScopeAllows(loads, token, true)) {
        return
      }
      store.current = record
      store.versions = versions
      store.conflicts = conflicts
      store.sections = latest?.sections ?? []
      store.evidence = evidence
      store.diff = null
    } catch (error) {
      if (alive()) {
        report(error, '病历详情加载失败')
      }
    }
  }

  async function createRecord(body: emrApi.EmrCreateInpatientBody & { patientId?: string }) {
    const snapshot = {
      token: loads.seq,
      category: store.category,
      encounterId: store.encounterId,
      registrationId: store.registrationId,
    }
    try {
      const key = stableWriteKey(actionBag, { scope: store.category, encounterId: store.encounterId, registrationId: store.registrationId, ...body })
      const created = store.category === 'OUTPATIENT'
        ? await emrApi.createOutpatientRecord(store.registrationId, {
          templateId: body.templateId,
          recordType: body.recordType,
          title: body.title,
          recordDate: body.recordDate,
          recordSeq: body.recordSeq,
          creationSource: body.creationSource,
          patientId: body.patientId ?? '',
        }, key)
        : await emrApi.createInpatientRecord(store.encounterId, {
          templateId: body.templateId,
          recordType: body.recordType,
          title: body.title,
          recordDate: body.recordDate,
          recordSeq: body.recordSeq,
          creationSource: body.creationSource,
        }, key)
      resetWriteKey(actionBag)
      if (!placeMatches(snapshot) || loads.seq !== snapshot.token) {
        return
      }
      const stayed = await loadRecords()
      if (!stayed || !placeMatches(snapshot)) {
        return
      }
      await openRecord(created.recordId)
    } catch (error) {
      if (placeMatches(snapshot) && loads.seq === snapshot.token) {
        report(error, '新建病历失败')
      }
    }
  }

  async function saveDraft() {
    if (!store.current || !visibility.value?.canSaveDraft) {
      return
    }
    store.errorMessage = ''
    const latest = store.versions[store.versions.length - 1]
    const recordId = store.current.recordId
    const snapshot = captureWrite(recordId)
    const body = { baseVersionNo: latest?.versionNo ?? 0, sections: store.sections, changeReason: '医生保存草稿' }
    const key = stableWriteKey(saveBag, { recordId, ...body })
    try {
      const saved = await emrApi.saveEmrDraft(recordId, body, key)
      resetWriteKey(saveBag)
      if (!writeAlive(snapshot)) {
        return
      }
      store.current = saved
      safeMessage('success', '草稿已保存')
      await openRecord(recordId)
    } catch (error) {
      if (writeAlive(snapshot)) {
        report(error, '保存草稿失败')
      }
    }
  }

  async function validateCurrent() {
    if (!store.current?.currentVersionId) {
      return null
    }
    store.errorMessage = ''
    const snapshot = captureWrite(store.current.recordId)
    const versionId = store.current.currentVersionId
    try {
      const result = await emrApi.validateEmr(snapshot.recordId, versionId)
      if (!writeAlive(snapshot)) {
        return null
      }
      if (result.valid && result.warningCount === 0) {
        safeMessage('success', '病历校验通过，无异常')
      } else if (result.blockingCount > 0) {
        safeMessage('error', `病历校验发现 ${result.blockingCount} 项阻断问题，请修正后再提交`)
      } else if (result.warningCount > 0) {
        safeMessage('warning', `病历校验存在 ${result.warningCount} 项警告，提交前请确认`)
      }
      return result
    } catch (error) {
      if (writeAlive(snapshot)) {
        report(error, '病历校验失败')
      }
      return null
    }
  }

  async function submitReview() {
    if (!store.current) {
      return
    }
    store.errorMessage = ''
    const recordId = store.current.recordId
    const version = store.current.version
    const snapshot = captureWrite(recordId)
    const key = stableWriteKey(actionBag, { action: 'submit', recordId, version })
    try {
      const saved = await emrApi.submitEmrReview(recordId, version, key)
      resetWriteKey(actionBag)
      if (!writeAlive(snapshot)) {
        return
      }
      store.current = saved
      safeMessage('success', '已提交审核')
      await openRecord(recordId)
    } catch (error) {
      if (writeAlive(snapshot)) {
        report(error, '提交审核失败')
      }
    }
  }

  async function withdrawReview() {
    if (!store.current) {
      return
    }
    store.errorMessage = ''
    const recordId = store.current.recordId
    const version = store.current.version
    const snapshot = captureWrite(recordId)
    const key = stableWriteKey(actionBag, { action: 'withdraw', recordId, version })
    try {
      const saved = await emrApi.withdrawEmrReview(recordId, version, key)
      resetWriteKey(actionBag)
      if (!writeAlive(snapshot)) {
        return
      }
      store.current = saved
      safeMessage('success', '已撤回审签')
      await openRecord(recordId)
    } catch (error) {
      if (writeAlive(snapshot)) {
        report(error, '撤回审签失败')
      }
    }
  }

  async function sign(attestation: string, overrideReason?: string) {
    if (!store.current?.currentVersionId || !visibility.value?.canSign) {
      return
    }
    const recordId = store.current.recordId
    const versionId = store.current.currentVersionId
    const snapshot = captureWrite(recordId)
    const trimmedOverride = overrideReason?.trim() ?? ''
    const body = {
      versionId,
      attestation,
      reviewed: true,
      ...(trimmedOverride ? { overrideReason: trimmedOverride } : {}),
    }
    const key = stableWriteKey(actionBag, { action: 'sign', recordId, ...body })
    try {
      await emrApi.signEmr(recordId, body, key)
      resetWriteKey(actionBag)
      if (!writeAlive(snapshot)) {
        return
      }
      closeSignOverride()
      safeMessage('success', '病历签名成功')
      await openRecord(recordId)
    } catch (error) {
      if (!writeAlive(snapshot)) {
        return
      }
      const message = toErrorMessage(error, '签名失败')
      if (!trimmedOverride && (message.includes('overrideReason') || message.includes('存在警告'))) {
        let warnings: string[] = []
        try {
          const validation = await emrApi.validateEmr(recordId, versionId)
          warnings = (validation.issues ?? [])
            .filter((issue) => !issue.blocking)
            .map((issue) => issue.message?.trim() ?? '')
            .filter(Boolean)
        } catch {
          warnings = []
        }
        if (!writeAlive(snapshot)) {
          return
        }
        if (warnings.length === 0) {
          warnings = [toErrorMessage(error, '存在警告，签名前必须填写放行原因')]
        }
        signOverrideWarnings.value = warnings
        signOverrideAttestation.value = attestation
        signOverrideReason.value = ''
        signOverrideOpen.value = true
        store.errorMessage = ''
        return
      }
      report(error, '签名失败')
    }
  }

  async function confirmSignWithOverride() {
    const reason = signOverrideReason.value.trim()
    if (!reason) {
      safeMessage('warning', '请填写知情放行原因')
      return
    }
    await sign(signOverrideAttestation.value || '已阅读并确认病历内容', reason)
  }

  async function amend(changeReason: string) {
    if (!store.current || !visibility.value?.canAmend) {
      return
    }
    store.errorMessage = ''
    const recordId = store.current.recordId
    const snapshot = captureWrite(recordId)
    const latest = store.versions[store.versions.length - 1]
    const body = { baseVersionNo: latest?.versionNo ?? 1, changeReason, sections: store.sections }
    const key = stableWriteKey(actionBag, { action: 'amend', recordId, ...body })
    try {
      const saved = await emrApi.amendEmr(recordId, body, key)
      resetWriteKey(actionBag)
      if (!writeAlive(snapshot)) {
        return
      }
      store.current = saved
      safeMessage('success', '病历修订已保存')
      await openRecord(recordId)
    } catch (error) {
      if (writeAlive(snapshot)) {
        report(error, '修订失败')
      }
    }
  }

  function clearArchiveToken() {
    confirmationId.value = ''
    toolCallId.value = ''
    boundArchiveType.value = ''
  }

  async function proposeArchive(type: 'PDF' | 'JSON', token = archiveSeq) {
    if (!store.current?.currentVersionId) {
      return null
    }
    const recordId = store.current.recordId
    const versionId = store.current.currentVersionId
    const loadsToken = loads.seq
    const encounterId = store.current.encounterId
    const args = { recordId, versionId, archiveType: type }
    const key = stableWriteKey(proposeBag, { encounterId: store.encounterId, args })
    const stillBound = () => token === archiveSeq
      && loads.disposed === false
      && loads.seq === loadsToken
      && store.current?.recordId === recordId
      && store.current?.currentVersionId === versionId
    try {
      const result = await proposeEmrArchiveTool({
        encounterId,
        args,
      }, key)
      if (!stillBound()) {
        return null
      }
      if (!result.confirmationId || !result.toolCallId) {
        throw new ApiError({ code: 50011, message: '归档确认令牌缺失', traceId: '', timestamp: new Date().toISOString() })
      }
      const next = bindArchiveToken(readBinding(), type, result.confirmationId, result.toolCallId)
      if (!next.confirmationId) {
        return null
      }
      resetWriteKey(proposeBag)
      writeBinding(next)
      return result
    } catch (error) {
      if (stillBound()) {
        writeBinding(clearArchiveBinding(readBinding(), archiveType.value))
        report(error, '获取归档确认令牌失败')
      }
      return null
    }
  }

  async function selectArchiveType(type: 'PDF' | 'JSON') {
    const token = ++archiveSeq
    writeBinding(clearArchiveBinding(readBinding(), type))
    await proposeArchive(type, token)
  }

  async function confirmArchive(): Promise<boolean> {
    if (!store.current?.currentVersionId || !archiveTokenAligned(boundArchiveType.value, archiveType.value, confirmationId.value)) {
      return false
    }
    const recordId = store.current.recordId
    const snapshot = captureWrite(recordId)
    const body = { versionId: store.current.currentVersionId, confirmationId: confirmationId.value, archiveType: archiveType.value }
    const key = stableWriteKey(archiveBag, { recordId, ...body })
    try {
      const archived = await emrApi.archiveEmrRecord(recordId, body, key)
      resetWriteKey(archiveBag)
      if (!writeAlive(snapshot)) {
        return false
      }
      clearArchiveToken()
      safeMessage('success', archived.qcRevisionNotice ? '归档完成，质控修订通知已透出' : '归档完成')
      await openRecord(recordId)
      return true
    } catch (error) {
      if (writeAlive(snapshot)) {
        report(error, '归档失败')
      }
      return false
    }
  }

  async function exportCurrent(format: 'PDF' | 'JSON') {
    if (!store.current?.currentVersionId || typeof document === 'undefined') {
      return
    }
    const recordId = store.current.recordId
    const snapshot = captureWrite(recordId)
    const body = { versionId: store.current.currentVersionId, format, includeEvidence: true }
    const key = stableWriteKey(exportBag, { recordId, ...body })
    try {
      const exported = await emrApi.exportEmrRecord(recordId, body, key)
      resetWriteKey(exportBag)
      if (!writeAlive(snapshot)) {
        return
      }
      const file = await emrApi.downloadEmrExport(exported.exportId)
      const url = URL.createObjectURL(file.blob)
      mountAndClickDownload(browserDownloadHost(), url, file.fileName || exported.fileName, (objectUrl) => URL.revokeObjectURL(objectUrl))
    } catch (error) {
      if (writeAlive(snapshot)) {
        report(error, '导出失败')
      }
    }
  }

  async function loadDiff(from: number, to: number) {
    if (!store.current) {
      return
    }
    const snapshot = captureWrite(store.current.recordId)
    try {
      const diff = await emrApi.fetchEmrDiff(snapshot.recordId, from, to)
      if (!writeAlive(snapshot)) {
        return
      }
      store.diff = diff
    } catch (error) {
      if (writeAlive(snapshot)) {
        report(error, '版本对比失败')
      }
    }
  }

  async function resolveConflict(conflictId: string, applySuggestedFix: boolean, note?: string) {
    if (!store.current) {
      return
    }
    store.errorMessage = ''
    const recordId = store.current.recordId
    const snapshot = captureWrite(recordId)
    const trimmedNote = note?.trim() ?? ''
    const body = {
      applySuggestedFix,
      version: store.current.version,
      ...(trimmedNote ? { note: trimmedNote } : {}),
    }
    const key = stableWriteKey(conflictBag, { conflictId, ...body })
    try {
      await emrApi.resolveEmrConflict(conflictId, body, key)
      resetWriteKey(conflictBag)
      if (!writeAlive(snapshot)) {
        return
      }
      safeMessage('success', '冲突已解决')
      await openRecord(recordId)
    } catch (error) {
      if (writeAlive(snapshot)) {
        const message = toErrorMessage(error, '解决冲突失败')
        if (message.includes('建议替换未命中章节正文')) {
          report(new Error('当前冲突无法自动替换建议，可改用「不采纳并填理由」或在病历中已手工处理后重试'), '解决冲突失败')
        } else {
          report(error, '解决冲突失败')
        }
      }
    }
  }

  function setSections(next: EmrSection[]) {
    store.sections = next
  }

  if (getCurrentInstance()) {
    onMounted(() => {
      applyQuery()
    })

    onUnmounted(() => {
      disposeAsyncScope(loads)
    })
  }

  watch(lockedTrack, (track) => {
    if (track && store.category !== track) {
      invalidateLoads()
      store.setCategory(track)
    }
  }, { flush: 'sync' })
  watch(() => store.category, (value) => {
    const locked = lockedTrack.value
    if (locked && value !== locked) {
      store.setCategory(locked)
    }
  }, { flush: 'sync' })

  watch(
    () => [route.query.category, route.query.encounterId, route.query.registrationId, route.query.recordId],
    () => {
      invalidateLoads()
      applyQuery()
      if (store.encounterId || store.registrationId) {
        void loadRecords()
      }
    },
  )

  return {
    store,
    lockedTrack,
    templates,
    visibility,
    unresolvedCount,
    archiveType,
    confirmationId,
    toolCallId,
    boundArchiveType,
    loadTemplates,
    ensureEncounterContext,
    invalidateLoads,
    loadRecords,
    openRecord,
    createRecord,
    saveDraft,
    validateCurrent,
    submitReview,
    withdrawReview,
    sign,
    signOverrideOpen,
    signOverrideWarnings,
    signOverrideReason,
    signOverrideAttestation,
    closeSignOverride,
    confirmSignWithOverride,
    amend,
    proposeArchive,
    selectArchiveType,
    confirmArchive,
    clearArchiveToken,
    exportCurrent,
    loadDiff,
    resolveConflict,
    setSections,
  }
}
