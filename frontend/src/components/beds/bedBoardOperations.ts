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

/**
 * 解析床位看板应选中的患者 encounterId：
 * 1) 优先 preferred（route.query.encounterId），但必须存在于床位 currentEncounterId 或已加载 encounters；
 * 2) 否则保留 current 中仍有效的患者；
 * 3) 再回退首个有占用床位的患者或 encounters 首个患者，避免无效 query 卡在空患者/白屏。
 */
export function resolveBedBoardEncounterId(
  beds: readonly Pick<BedResource, 'currentEncounterId'>[],
  encounters: readonly { encounterId: string }[],
  preferredEncounterId?: unknown,
  currentEncounterId?: unknown,
): string {
  const exists = (id: string) => beds.some((bed) => bed.currentEncounterId === id)
    || encounters.some((encounter) => encounter.encounterId === id)
  const preferred = typeof preferredEncounterId === 'string' ? preferredEncounterId.trim() : ''
  if (preferred && exists(preferred)) {
    return preferred
  }
  const current = typeof currentEncounterId === 'string' ? currentEncounterId.trim() : ''
  if (current && exists(current)) {
    return current
  }
  return beds.find((bed) => Boolean(bed.currentEncounterId))?.currentEncounterId
    ?? encounters[0]?.encounterId
    ?? ''
}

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
