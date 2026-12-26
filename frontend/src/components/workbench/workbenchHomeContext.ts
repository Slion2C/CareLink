import type { Component } from 'vue'
import type { Encounter } from '@/api/encounters'
import type { QcRow } from '@/composables/useQualityControl'
import type { useWorkbenchHomeState } from './useWorkbenchHome'

export type WorkbenchHomeCtx = ReturnType<typeof useWorkbenchHomeState> & {
  displayName: typeof import('@/utils/labels').displayName
  fmtDateTime: typeof import('@/utils/labels').fmtDateTime
  labelOf: typeof import('@/utils/labels').labelOf
  nameWithId: typeof import('@/utils/labels').nameWithId
  SPECIALTY_OPTIONS: typeof import('@/utils/clinicalDictionaries').SPECIALTY_OPTIONS
  openQcRecord: (row: QcRow) => void
  navigateWithEncounter: (row: Encounter, target: 'emr' | 'orders' | 'beds' | 'discharge') => void
  WorkbenchDashboard: Component
}
