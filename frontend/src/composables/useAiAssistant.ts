import { getCurrentInstance, onUnmounted, ref, watch } from 'vue'
import * as aiApi from '../api/ai'
import { fetchEmrTemplates, type EmrTemplate } from '../api/emr'
import { fetchOrders, type Order } from '../api/orders'
import { useAiAssistantStore } from '../stores/aiAssistant'
import { useEmrEditorStore } from '../stores/emrEditor'
import {
  asyncScopeAllows,
  createAsyncScope,
  disposeAsyncScope,
  inpatientAiBlockMessage,
  nextAsyncToken,
  rejectIntentBody,
  requireInpatientEncounterId,
  runCancelGeneration,
  safeMessage,
  templatesForConsultationTrack,
  toErrorMessage,
} from './clinicalAsync'
import { emptyWriteKey, resetWriteKey, stableWriteKey, type WriteKeyBag } from '../utils/stableWriteKey'

export type { Order }
export { modelDisplayLabel } from '../api/ai'
export { requireInpatientEncounterId, inpatientAiBlockMessage, rejectIntentBody, templatesForConsultationTrack }

const POLL_LIMIT = 30
const POLL_MS = 1000

export function useAiAssistant(onFinished?: () => Promise<void> | void) {
  const assistant = useAiAssistantStore()
  const emr = useEmrEditorStore()
  const templates = ref<EmrTemplate[]>([])
  const generateBag: WriteKeyBag = emptyWriteKey()
  const cancelBag: WriteKeyBag = emptyWriteKey()
  const intentBag: WriteKeyBag = emptyWriteKey()
  const reviewBag: WriteKeyBag = emptyWriteKey()
  const requests = createAsyncScope()
  const polls = createAsyncScope()
  let pollTimer: ReturnType<typeof setTimeout> | null = null

  function clearTimer() {
    if (pollTimer != null) {
      clearTimeout(pollTimer)
      pollTimer = null
    }
  }

  function fail(message: string) {
    assistant.errorMessage = message
    safeMessage('error', message)
  }

  function contextKey(): string {
    return `${emr.category}:${emr.encounterId}:${emr.current?.recordId ?? ''}`
  }

  watch(() => [emr.category, emr.encounterId, emr.current?.recordId ?? ''] as const, () => {
    nextAsyncToken(requests)
    nextAsyncToken(polls)
    clearTimer()
    assistant.polling = false
  }, { flush: 'sync' })

  if (getCurrentInstance()) {
    onUnmounted(() => {
      disposeAsyncScope(requests)
      disposeAsyncScope(polls)
      clearTimer()
      assistant.polling = false
    })
  }

  function poll(generationId: string, context: string, attempt = 0) {
    clearTimer()
    const token = nextAsyncToken(polls)
    const alive = () => asyncScopeAllows(polls, token, contextKey() === context)
    assistant.polling = true
    pollTimer = setTimeout(async () => {
      if (!alive()) {
        return
      }
      try {
        const task = await aiApi.fetchGeneration(generationId)
        if (!alive()) {
          return
        }
        assistant.generation = task
        if (task.status === 'SUCCEEDED') {
          assistant.polling = false
          if (!alive()) {
            return
          }
          try {
            await onFinished?.()
          } catch (error) {
            if (alive()) {
              fail(toErrorMessage(error, '生成完成后的刷新失败'))
            }
          }
          return
        }
        if (task.status === 'FAILED' || task.status === 'CANCELLED' || attempt + 1 >= POLL_LIMIT) {
          assistant.polling = false
          if (task.status === 'FAILED') {
            fail(task.errorMessage || 'AI 生成失败')
          }
          return
        }
        if (!alive()) {
          return
        }
        poll(generationId, context, attempt + 1)
      } catch (error) {
        if (!alive()) {
          return
        }
        assistant.polling = false
        fail(toErrorMessage(error, '生成进度查询失败'))
      }
    }, POLL_MS)
  }

  async function loadTemplates() {
    const token = nextAsyncToken(requests)
    const context = contextKey()
    try {
      const rows = await fetchEmrTemplates()
      if (!asyncScopeAllows(requests, token, contextKey() === context)) {
        return
      }
      templates.value = rows
    } catch (error) {
      if (!asyncScopeAllows(requests, token, contextKey() === context)) {
        return
      }
      fail(toErrorMessage(error, '病历模板加载失败'))
    }
  }

  function blockedEncounter(): string | null {
    return inpatientAiBlockMessage(emr.category, emr.encounterId)
  }

  async function generate(body: aiApi.GenerateEmrRequest) {
    const blocked = blockedEncounter()
    if (blocked) {
      fail(blocked)
      return
    }
    const encounterId = requireInpatientEncounterId(emr.category, emr.encounterId)
    if (!encounterId) {
      fail('请先填写住院编号')
      return
    }
    const token = nextAsyncToken(requests)
    const context = contextKey()
    const alive = () => asyncScopeAllows(requests, token, contextKey() === context)
    const key = stableWriteKey(generateBag, { encounterId, ...body })
    assistant.errorMessage = ''
    try {
      const task = await aiApi.startEncounterGeneration(encounterId, body, key)
      if (!alive()) {
        return
      }
      resetWriteKey(generateBag)
      assistant.generation = task
      poll(task.generationId, context)
    } catch (error) {
      if (!alive()) {
        return
      }
      fail(toErrorMessage(error, '生成任务创建失败'))
    }
  }

  async function cancel() {
    const task = assistant.generation
    if (!task) {
      return
    }
    const token = nextAsyncToken(requests)
    nextAsyncToken(polls)
    clearTimer()
    assistant.polling = false
    const context = contextKey()
    const generationId = task.generationId
    await runCancelGeneration(generationId, {
      fetchTask: (currentId) => aiApi.fetchEmrGeneration(currentId),
      cancelTask: (currentId, version, key) => aiApi.cancelGeneration(currentId, version, key),
      nextKey: () => stableWriteKey(cancelBag, { action: 'cancel', generationId }),
      resetKey: () => resetWriteKey(cancelBag),
      stillCurrent: () => asyncScopeAllows(requests, token, contextKey() === context),
      applyTask: (next) => {
        assistant.generation = next
      },
      fail,
      stopPoll: () => {
        clearTimer()
        assistant.polling = false
      },
    })
  }

  async function parse(utterance: string) {
    const blocked = blockedEncounter()
    if (blocked) {
      fail(blocked)
      return
    }
    const encounterId = requireInpatientEncounterId(emr.category, emr.encounterId)
    if (!encounterId) {
      fail('请先填写住院编号')
      return
    }
    const token = nextAsyncToken(requests)
    const context = contextKey()
    const recordId = emr.current?.recordId ?? null
    const key = stableWriteKey(intentBag, { encounterId, utterance, recordId })
    try {
      const intent = await aiApi.parseIntent(encounterId, utterance, recordId, key)
      if (!asyncScopeAllows(requests, token, contextKey() === context)) {
        return
      }
      resetWriteKey(intentBag)
      assistant.intent = intent
      assistant.selectedActionIds = []
      assistant.errorMessage = ''
    } catch (error) {
      if (!asyncScopeAllows(requests, token, contextKey() === context)) {
        return
      }
      fail(toErrorMessage(error, '意图解析失败'))
    }
  }

  function toggleAction(actionId: string, selected: boolean) {
    const next = new Set(assistant.selectedActionIds)
    if (selected) {
      next.add(actionId)
    } else {
      next.delete(actionId)
    }
    assistant.selectedActionIds = [...next]
  }

  async function confirmSelected() {
    const intent = assistant.intent
    if (!intent || assistant.selectedActionIds.length === 0) {
      return
    }
    const token = nextAsyncToken(requests)
    const context = contextKey()
    const key = stableWriteKey(intentBag, { intentId: intent.intentId, ids: assistant.selectedActionIds })
    try {
      const confirmed = await aiApi.confirmIntent(intent.intentId, assistant.selectedActionIds, key)
      if (!asyncScopeAllows(requests, token, contextKey() === context)) {
        return
      }
      resetWriteKey(intentBag)
      assistant.intent = confirmed
      assistant.errorMessage = ''
    } catch (error) {
      if (!asyncScopeAllows(requests, token, contextKey() === context)) {
        return
      }
      fail(toErrorMessage(error, '确认意图失败'))
    }
  }

  async function reject(reason: string) {
    const intent = assistant.intent
    if (!intent || !reason.trim()) {
      return
    }
    const token = nextAsyncToken(requests)
    const context = contextKey()
    const body = rejectIntentBody(intent, reason.trim())
    const key = stableWriteKey(intentBag, { intentId: intent.intentId, ...body })
    try {
      const rejected = await aiApi.rejectIntent(intent.intentId, body, key)
      if (!asyncScopeAllows(requests, token, contextKey() === context)) {
        return
      }
      resetWriteKey(intentBag)
      assistant.intent = rejected
      assistant.errorMessage = ''
    } catch (error) {
      if (!asyncScopeAllows(requests, token, contextKey() === context)) {
        return
      }
      fail(toErrorMessage(error, '拒绝意图失败'))
    }
  }

  async function loadOrders(): Promise<Order[]> {
    const blocked = blockedEncounter()
    if (blocked) {
      fail(blocked)
      return []
    }
    const encounterId = requireInpatientEncounterId(emr.category, emr.encounterId)
    if (!encounterId) {
      fail('请先填写住院编号')
      return []
    }
    const token = nextAsyncToken(requests)
    const context = contextKey()
    try {
      const page = await fetchOrders(encounterId, { page: 1, size: 50 })
      if (!asyncScopeAllows(requests, token, contextKey() === context)) {
        return []
      }
      assistant.errorMessage = ''
      return page.items
    } catch (error) {
      if (!asyncScopeAllows(requests, token, contextKey() === context)) {
        return []
      }
      fail(toErrorMessage(error, '医嘱加载失败'))
      return []
    }
  }

  async function reviewOrder(orderId: string, focus: string) {
    const blocked = blockedEncounter()
    if (blocked) {
      fail(blocked)
      return
    }
    const encounterId = requireInpatientEncounterId(emr.category, emr.encounterId)
    if (!encounterId) {
      fail('请先填写住院编号')
      return
    }
    const token = nextAsyncToken(requests)
    const context = contextKey()
    const key = stableWriteKey(reviewBag, { encounterId, orderId, focus })
    try {
      const recommendation = await aiApi.preReviewOrder(encounterId, orderId, focus, key)
      if (!asyncScopeAllows(requests, token, contextKey() === context)) {
        return
      }
      resetWriteKey(reviewBag)
      assistant.recommendation = recommendation
      assistant.errorMessage = ''
    } catch (error) {
      if (!asyncScopeAllows(requests, token, contextKey() === context)) {
        return
      }
      fail(toErrorMessage(error, '医嘱预审失败'))
    }
  }

  return {
    assistant,
    templates,
    clearPoll: clearTimer,
    loadTemplates,
    generate,
    cancel,
    parse,
    toggleAction,
    confirmSelected,
    reject,
    loadOrders,
    reviewOrder,
  }
}
