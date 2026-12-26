import { ref } from 'vue'
import { defineStore, getActivePinia } from 'pinia'
import type { AssistantAction } from '@/api/assistant'

export const AI_PREFILL_STORAGE_KEY = 'ai-pending-prefill'

function readPending(): AssistantAction | null {
  try {
    if (typeof sessionStorage === 'undefined') {
      return null
    }
    const raw = sessionStorage.getItem(AI_PREFILL_STORAGE_KEY)
    if (!raw) return null
    const parsed = JSON.parse(raw) as AssistantAction | null
    return parsed && typeof parsed === 'object' ? parsed : null
  } catch {
    return null
  }
}

function writePending(action: AssistantAction): void {
  try {
    if (typeof sessionStorage !== 'undefined') {
      sessionStorage.setItem(AI_PREFILL_STORAGE_KEY, JSON.stringify(action))
    }
  } catch {
    // 存储不可用时忽略预填持久化
  }
}

function removePending(): void {
  try {
    if (typeof sessionStorage !== 'undefined') {
      sessionStorage.removeItem(AI_PREFILL_STORAGE_KEY)
    }
  } catch {
    // 存储不可用时忽略清理失败
  }
}

export const useAiPrefillStore = defineStore('aiPrefill', () => {
  const pending = ref<AssistantAction | null>(readPending())

  function setPending(action: AssistantAction): void {
    pending.value = action
    writePending(action)
  }

  function consumePending(predicate?: (action: AssistantAction) => boolean): AssistantAction | null {
    const current = pending.value ?? readPending()
    if (!current) {
      return null
    }
    if (predicate && !predicate(current)) {
      return null
    }
    pending.value = null
    removePending()
    return current
  }

  function clear(): void {
    pending.value = null
    removePending()
  }

  return {
    pending,
    setPending,
    consumePending,
    clear,
  }
})

export function getActiveAiPrefill(): ReturnType<typeof useAiPrefillStore> | null {
  try {
    const pinia = getActivePinia()
    if (!pinia) return null
    return useAiPrefillStore(pinia)
  } catch {
    return null
  }
}

export function readPendingAiPrefill(): AssistantAction | null {
  const store = getActiveAiPrefill()
  if (store) {
    return store.pending ?? readPending()
  }
  return readPending()
}

export function setPendingAiPrefill(action: AssistantAction): void {
  const store = getActiveAiPrefill()
  if (store) {
    store.setPending(action)
    return
  }
  writePending(action)
}

export function consumePendingAiPrefill(
  predicate?: (action: AssistantAction) => boolean,
): AssistantAction | null {
  const store = getActiveAiPrefill()
  if (store) {
    return store.consumePending(predicate)
  }
  const current = readPending()
  if (!current) {
    return null
  }
  if (predicate && !predicate(current)) {
    return null
  }
  removePending()
  return current
}
