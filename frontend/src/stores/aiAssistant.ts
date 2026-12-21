import { defineStore } from 'pinia'
import { ref } from 'vue'
import type { AiRecommendation, GenerationTask, IntentResult } from '../api/ai'

export const useAiAssistantStore = defineStore('aiAssistant', () => {
  const open = ref(false)
  const tab = ref<'generate' | 'intent' | 'review'>('generate')
  const generation = ref<GenerationTask | null>(null)
  const intent = ref<IntentResult | null>(null)
  const selectedActionIds = ref<string[]>([])
  const recommendation = ref<AiRecommendation | null>(null)
  const polling = ref(false)
  const errorMessage = ref('')

  return {
    open,
    tab,
    generation,
    intent,
    selectedActionIds,
    recommendation,
    polling,
    errorMessage,
  }
})
