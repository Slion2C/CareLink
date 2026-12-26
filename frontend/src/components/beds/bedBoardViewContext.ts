import type { BedInfo } from '@/components/CanvasBedMap.vue'
import type { BedResource } from '@/api/config'
import type { useBedBoardViewState } from './useBedBoardViewState'

export type BedBoardViewCtx = ReturnType<typeof useBedBoardViewState> & {
  bedStatusLabel: typeof import('@/utils/labels').bedStatusLabel
  displayName: typeof import('@/utils/labels').displayName
  fmtDateTime: typeof import('@/utils/labels').fmtDateTime
  labelOf: typeof import('@/utils/labels').labelOf
  nameWithId: typeof import('@/utils/labels').nameWithId
  formatDailyFee: typeof import('./transferRecommendation').formatDailyFee
  formatFeeDelta: typeof import('./transferRecommendation').formatFeeDelta
  doctorTitleLabel: typeof import('./transferRecommendation').doctorTitleLabel
  transferEngineLabel: typeof import('./transferRecommendation').transferEngineLabel
  transferScopeLabel: typeof import('./transferRecommendation').transferScopeLabel
  isAddBedOptionDisabled: typeof import('./transferRecommendation').isAddBedOptionDisabled
  addBedOptionDisabledHint: typeof import('./transferRecommendation').addBedOptionDisabledHint
  pickCadBed: (bed: BedInfo) => void
  pickBed: (bed: BedResource) => void
  createTemp: () => Promise<void>
}
