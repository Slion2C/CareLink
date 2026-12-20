import { computed, ref } from 'vue'
import { defineStore } from 'pinia'

export interface InpatientContext {
  encounterId: string
  patientId: string
  inpatientNo: string
  wardId: string | null
  bedCode: string | null
}

export const useInpatientContextStore = defineStore('inpatientContext', () => {
  const current = ref<InpatientContext | null>(null)
  const hasEncounter = computed(() => current.value != null)

  function setCurrent(context: InpatientContext) {
    current.value = { ...context }
  }

  function clear() {
    current.value = null
  }

  return { current, hasEncounter, setCurrent, clear }
})
