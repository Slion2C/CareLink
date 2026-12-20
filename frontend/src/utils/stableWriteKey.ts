export interface WriteKeyBag {
  key: string
  fingerprint: string
}

export function emptyWriteKey(): WriteKeyBag {
  return { key: '', fingerprint: '' }
}

/** 同一负载复用同一个 Idempotency-Key；内容变化或成功后清空再换新键。 */
export function stableWriteKey(bag: WriteKeyBag, payload: unknown): string {
  const fingerprint = JSON.stringify(payload)
  if (!bag.key || bag.fingerprint !== fingerprint) {
    const raw = globalThis.crypto?.randomUUID?.() ?? `${Date.now().toString(36)}-${Math.random().toString(36).slice(2)}`
    bag.key = raw.replace(/-/g, '').slice(0, 32)
    bag.fingerprint = fingerprint
  }
  return bag.key
}

export function resetWriteKey(bag: WriteKeyBag) {
  bag.key = ''
  bag.fingerprint = ''
}
