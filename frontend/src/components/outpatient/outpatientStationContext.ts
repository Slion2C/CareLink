import type { useOutpatientStation } from './useOutpatientStation'

export type OutpatientStationCtx = ReturnType<typeof useOutpatientStation> & {
  displayName: typeof import('@/utils/labels').displayName
}
