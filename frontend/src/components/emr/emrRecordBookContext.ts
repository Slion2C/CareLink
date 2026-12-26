import type { EmrPatientBox, EmrTimelineItem } from '@/api/emr'
import type { AllergyProfileView } from '@/api/allergy'
import type { EmrBookPage } from './emrPatientTimeline'

export interface EmrRecordBookProps {
  patient: EmrPatientBox
  pages: EmrBookPage[]
  pageIndex: number
  allergyProfile: AllergyProfileView | null
  allergyLoading: boolean
  allergyError: string
  canOpenRecord: (item: EmrTimelineItem) => boolean
  readonlyHint?: (item: EmrTimelineItem) => string
  focusRecordId?: string | null
  highlightPendingSign?: boolean
  canCreateAllergy?: boolean
  canConfirmAllergy?: boolean
  canReviewAllergy?: boolean
  allergySubmitting?: boolean
}

export interface EmrRecordBookEmits {
  (e: 'update:pageIndex', index: number): void
  (e: 'open-record', item: EmrTimelineItem): void
  (e: 'retry-allergy'): void
  (e: 'confirm-none-known'): void
  (e: 'confirm-allergy-item', allergyId: string): void
  (e: 'create-allergy', payload: {
    allergenName: string
    allergyType: string
    severity: string
    reaction: string
  }): void
}
