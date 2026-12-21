import { defineStore } from 'pinia'
import { ref } from 'vue'
import type { EmrConflict, EmrDiff, EmrEvidence, EmrRecord, EmrSection, EmrVersion } from '../api/emr'

export const useEmrEditorStore = defineStore('emrEditor', () => {
  const category = ref<'INPATIENT' | 'OUTPATIENT'>('INPATIENT')
  const encounterId = ref('')
  const registrationId = ref('')
  const patientId = ref('')
  const records = ref<EmrRecord[]>([])
  const current = ref<EmrRecord | null>(null)
  const sections = ref<EmrSection[]>([])
  const versions = ref<EmrVersion[]>([])
  const diff = ref<EmrDiff | null>(null)
  const evidence = ref<EmrEvidence[]>([])
  const conflicts = ref<EmrConflict[]>([])
  const loading = ref(false)
  const errorMessage = ref('')

  function resetDetail() {
    current.value = null
    sections.value = []
    versions.value = []
    diff.value = null
    evidence.value = []
    conflicts.value = []
  }

  function setCategory(next: 'INPATIENT' | 'OUTPATIENT') {
    if (category.value === next) {
      return
    }
    category.value = next
    records.value = []
    resetDetail()
    if (next === 'INPATIENT') {
      registrationId.value = ''
      patientId.value = ''
    } else {
      encounterId.value = ''
      patientId.value = ''
    }
  }

  function adoptTrack(next: 'INPATIENT' | 'OUTPATIENT') {
    if (category.value !== next) {
      records.value = []
      resetDetail()
      category.value = next
    }
    if (next === 'INPATIENT') {
      registrationId.value = ''
      patientId.value = ''
    } else {
      encounterId.value = ''
      patientId.value = ''
    }
  }

  return {
    category,
    encounterId,
    registrationId,
    patientId,
    records,
    current,
    sections,
    versions,
    diff,
    evidence,
    conflicts,
    loading,
    errorMessage,
    resetDetail,
    setCategory,
    adoptTrack,
  }
})
