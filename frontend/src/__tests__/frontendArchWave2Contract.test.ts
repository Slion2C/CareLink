import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import {
  AI_PREFILL_STORAGE_KEY,
  consumePendingAiPrefill,
  readPendingAiPrefill,
  setPendingAiPrefill,
  useAiPrefillStore,
} from '../stores/aiPrefill'

const ROOT = resolve(__dirname, '..')

function memoryStorage() {
  const data = new Map<string, string>()
  return {
    getItem: (key: string) => data.get(key) ?? null,
    setItem: (key: string, value: string) => { data.set(key, String(value)) },
    removeItem: (key: string) => { data.delete(key) },
    clear: () => { data.clear() },
  }
}

function countLines(relPath: string): number {
  return readFileSync(resolve(ROOT, relPath), 'utf8').split(/\r?\n/).length
}

describe('前端架构 Wave 2 契约：Pinia 预填收口与贴线 .vue 安全减负', () => {
  let sessionStore: ReturnType<typeof memoryStorage>

  beforeEach(() => {
    sessionStore = memoryStorage()
    vi.stubGlobal('sessionStorage', sessionStore)
    setActivePinia(createPinia())
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('aiPrefill Pinia helper 支持条件消费（不匹配不误删，匹配才同时清空内存与 sessionStorage）', () => {
    setPendingAiPrefill({
      type: 'prefill',
      navigateTo: '/orders',
      label: '填入批量医嘱',
      payload: { form: 'batch-orders', batchText: '头孢曲松 2g qd' },
    })

    expect(readPendingAiPrefill()?.payload.form).toBe('batch-orders')
    expect(useAiPrefillStore().pending?.payload.form).toBe('batch-orders')
    expect(sessionStore.getItem(AI_PREFILL_STORAGE_KEY)).toContain('batch-orders')

    // 其他页面按条件尝试消费时，不匹配不应误删
    const skipped = consumePendingAiPrefill((action) => action.payload?.form === 'admission')
    expect(skipped).toBeNull()
    expect(useAiPrefillStore().pending?.payload.form).toBe('batch-orders')
    expect(sessionStore.getItem(AI_PREFILL_STORAGE_KEY)).toContain('batch-orders')

    // 目标页面命中条件后消费并同时清空 Pinia 与 sessionStorage
    const consumed = consumePendingAiPrefill((action) => action.payload?.form === 'batch-orders')
    expect(consumed?.payload.batchText).toBe('头孢曲松 2g qd')
    expect(useAiPrefillStore().pending).toBeNull()
    expect(sessionStore.getItem(AI_PREFILL_STORAGE_KEY)).toBeNull()
  })

  it('7 处 ai-pending-prefill 消费/写入全部收口到 stores/aiPrefill，不再散落裸 sessionStorage 读写', () => {
    const targets = [
      'composables/usePersonalAssistant.ts',
      'components/admission/useAdmissionList.ts',
      'components/handover/useHandoverSafety.ts',
      'components/orders/useOrderManagement.ts',
      'views/DischargeSettlementView.vue',
      'components/nursing/useNursingWorkbench.ts',
      'views/QualityControlView.vue',
    ]
    for (const rel of targets) {
      const src = readFileSync(resolve(ROOT, rel), 'utf8')
      expect(src, `${rel} 不应再裸调 sessionStorage 读写 ai-pending-prefill`).not.toMatch(
        /sessionStorage\.(getItem|setItem|removeItem)\(\s*(['"]ai-pending-prefill['"]|AI_PREFILL_STORAGE_KEY)\s*[),]/,
      )
      expect(src, `${rel} 应接入 stores/aiPrefill`).toContain('stores/aiPrefill')
    }
  })

  it('原 3 个 497~500 行贴线 .vue 均已减负至 <= 380 行，为后续演进留出充足余量', () => {
    expect(countLines('components/outpatient/OutpatientPrescriptionPanel.vue')).toBeLessThanOrEqual(380)
    expect(countLines('views/NursingWorkbenchView.vue')).toBeLessThanOrEqual(380)
    expect(countLines('components/outpatient/OutpatientAllergyPanel.vue')).toBeLessThanOrEqual(380)
  })
})
