import type { OutpatientCallStation } from '@/composables/useOutpatientCall'
import type { OutpatientCallView } from '@/api/outpatientCall'

export interface OutpatientQueueSidebarProps {
  station: OutpatientCallStation
  registrationId: string
  patientId: string
}

export interface OutpatientQueueSidebarEmits {
  (e: 'update:registrationId', value: string): void
  (e: 'update:patientId', value: string): void
  (e: 'confirm-arrival', call: OutpatientCallView): void
  (e: 'complete-visit', call: OutpatientCallView): void
}
