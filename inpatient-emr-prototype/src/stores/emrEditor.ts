import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import type { EmrDocType } from '@/types'

export const useEmrEditorStore = defineStore('emrEditor', () => {
  const activeDocId = ref('emr-101-adm')
  const activeDocType = ref<EmrDocType>('ADMISSION')
  const dirty = ref(false)
  const readonlyLocked = ref(false)

  const lockLabel = computed(() => (readonlyLocked.value ? '已签名 · 只读锁定' : dirty.value ? '有未保存修改' : '草稿可编辑'))

  function markDirty(val = true) {
    dirty.value = val
  }

  function setLocked(val: boolean) {
    readonlyLocked.value = val
  }

  return { activeDocId, activeDocType, dirty, readonlyLocked, lockLabel, markDirty, setLocked }
})
