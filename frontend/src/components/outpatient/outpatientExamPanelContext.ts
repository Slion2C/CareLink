import type { OutpatientExamStation } from '@/composables/useOutpatientExam'

export interface OutpatientExamPanelProps {
  station: OutpatientExamStation
  registrationId: string
  patientId: string
}
