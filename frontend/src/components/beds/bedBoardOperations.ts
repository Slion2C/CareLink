import type { BedResource } from '@/api/config'

export type BedBoardPhase =
  | 'UNSELECTED'
  | 'EMPTY'
  | 'RESERVED'
  | 'OCCUPIED'
  | 'CLEANING'
  | 'MAINTENANCE'
  | 'LOCKED'
  | 'UNAVAILABLE'

export interface BedBoardOperationFlags {
  canManageBed?: boolean
  canRecommendBed?: boolean
}

export interface BedBoardOperationState {
  phase: BedBoardPhase
  canOccupy: boolean
  canRelease: boolean
  canTransfer: boolean
  canRecommend: boolean
  hint: string
}

type BedOperationResource = Pick<BedResource, 'status' | 'currentEncounterId' | 'isLocked' | 'lockReason'>
type BedTransferTarget = Pick<BedResource, 'bedId' | 'status' | 'isLocked'>

export function resolveBedBoardOperations(
  bed: BedOperationResource | null | undefined,
  flags: BedBoardOperationFlags = {},
): BedBoardOperationState {
  const manage = Boolean(flags.canManageBed)
  const recommend = Boolean(flags.canRecommendBed)
  if (!bed) {
    return {
      phase: 'UNSELECTED',
      canOccupy: false,
      canRelease: false,
      canTransfer: false,
      canRecommend: recommend,
      hint: '请先选择床位',
    }
  }
  if (bed.status === 'OCCUPIED') {
    return {
      phase: 'OCCUPIED',
      canOccupy: false,
      canRelease: manage,
      canTransfer: manage && Boolean(bed.currentEncounterId),
      canRecommend: recommend,
      hint: '床位占用中：可释放床位或转床',
    }
  }
  if (bed.status === 'RESERVED') {
    return {
      phase: 'RESERVED',
      canOccupy: false,
      canRelease: manage,
      canTransfer: manage && Boolean(bed.currentEncounterId),
      canRecommend: recommend,
      hint: '床位已预留：可释放床位或转床',
    }
  }
  if (bed.status === 'AVAILABLE') {
    if (bed.isLocked === true) {
      const reason = bed.lockReason?.trim()
      return {
        phase: 'LOCKED',
        canOccupy: false,
        canRelease: false,
        canTransfer: false,
        canRecommend: recommend,
        hint: reason ? `床位已锁定（${reason}），暂不可占用` : '床位已锁定，暂不可占用',
      }
    }
    return {
      phase: 'EMPTY',
      canOccupy: manage,
      canRelease: false,
      canTransfer: false,
      canRecommend: recommend,
      hint: '空床可占用：请选择待分床患者后确认占床',
    }
  }
  if (bed.status === 'CLEANING') {
    return {
      phase: 'CLEANING',
      canOccupy: false,
      canRelease: false,
      canTransfer: false,
      canRecommend: recommend,
      hint: '床位清洁中，暂不可占用或释放',
    }
  }
  if (bed.status === 'MAINTENANCE') {
    return {
      phase: 'MAINTENANCE',
      canOccupy: false,
      canRelease: false,
      canTransfer: false,
      canRecommend: recommend,
      hint: '床位维修中，暂不可操作',
    }
  }
  if (bed.status === 'DISABLED') {
    return {
      phase: 'UNAVAILABLE',
      canOccupy: false,
      canRelease: false,
      canTransfer: false,
      canRecommend: recommend,
      hint: '床位已停用，暂不可操作',
    }
  }
  return {
    phase: 'UNAVAILABLE',
    canOccupy: false,
    canRelease: false,
    canTransfer: false,
    canRecommend: recommend,
    hint: '当前床位状态暂不可操作',
  }
}

export function canTransferToTargetBed(
  target: BedTransferTarget | null | undefined,
  currentBedId?: string | null,
): boolean {
  if (!target || !target.bedId) {
    return false
  }
  if (currentBedId && target.bedId === currentBedId) {
    return false
  }
  return target.status === 'AVAILABLE' && !target.isLocked
}
