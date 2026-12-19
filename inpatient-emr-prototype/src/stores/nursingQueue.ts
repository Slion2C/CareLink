import { defineStore } from 'pinia'
import { ref } from 'vue'

export const useNursingQueueStore = defineStore('nursingQueue', () => {
  const pendingCount = ref(2)
  const shiftFilter = ref<string>('全部')
  const statusFilter = ref<string>('全部')

  function setPendingCount(n: number) {
    pendingCount.value = n
  }

  return { pendingCount, shiftFilter, statusFilter, setPendingCount }
})
