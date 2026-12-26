import type { Ref, ComputedRef } from 'vue'
import type { EmrSection } from '@/api/emr'
import type { EmrPatientBox, EmrTimelineItem } from '@/composables/useEmrPatientTimeline'
import type { useEmrWorkbench } from './useEmrWorkbench'
import type { SupplementSectionPreset } from './emrSupplementSections'

export type EmrWorkbenchCtx = ReturnType<typeof useEmrWorkbench> & {
  availableSupplements: ComputedRef<SupplementSectionPreset[]>
  addSupplementSection: (code: string) => void
  removeSupplementSectionByCode: (code: string) => void
  canRemoveSection: (code: string) => boolean
  sectionPlaceholder: (section: Pick<EmrSection, 'code' | 'title'>) => string
  patientKeyword: Ref<string>
  filteredPatients: ComputedRef<EmrPatientBox[]>
  syncSelectedPatientContext: () => boolean
  syncRouteEncounterId: (encounterId: string) => void
  selectPatientBox: (box: EmrPatientBox) => Promise<void>
  timelineRecordTrack: (item: EmrTimelineItem) => 'INPATIENT' | 'OUTPATIENT'
  timelineSameTrack: (item: EmrTimelineItem) => boolean
  timelineReadonlyHint: (item: EmrTimelineItem) => string
  canOpenTimelineRecord: (item: EmrTimelineItem) => boolean
  openTimelineRecord: (item: EmrTimelineItem) => Promise<void>
  openCreateDialog: () => void
  createRecord: () => Promise<void>
  openArchive: () => Promise<void>
  emrSectionLabel: typeof import('@/utils/labels').emrSectionLabel
  fmtDateTime: typeof import('@/utils/labels').fmtDateTime
  labelOf: typeof import('@/utils/labels').labelOf
  todayInShanghai: typeof import('@/utils/labels').todayInShanghai
  emrCategoryLabel: typeof import('./emrPatientTimeline').emrCategoryLabel
  recordStatusLabel: typeof import('./emrPatientTimeline').recordStatusLabel
  allergyStatusLabel: typeof import('./emrPatientTimeline').allergyStatusLabel
}
