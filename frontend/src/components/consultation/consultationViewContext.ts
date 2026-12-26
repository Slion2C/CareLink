import type { useConsultationView } from './useConsultationView'

export type ConsultationViewCtx = ReturnType<typeof useConsultationView> & {
  labelOf: typeof import('@/utils/labels').labelOf
}
