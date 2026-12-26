import type { useDischargeSettlement } from './useDischargeSettlement'

export type DischargeSettlementCtx = ReturnType<typeof useDischargeSettlement> & {
  displayName: typeof import('@/utils/labels').displayName
  fmtDateShanghai: typeof import('@/utils/labels').fmtDateShanghai
  fmtDateTime: typeof import('@/utils/labels').fmtDateTime
  labelOf: typeof import('@/utils/labels').labelOf
  changeEncounter: (encounterId: string) => Promise<void>
  doRefreshAccount: () => Promise<void>
}
