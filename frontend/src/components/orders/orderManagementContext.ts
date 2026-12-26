import type { useOrderManagement } from './useOrderManagement'
import type { OrderItemType } from './orderItemCatalog'

export type OrderManagementCtx = ReturnType<typeof useOrderManagement> & {
  displayName: typeof import('@/utils/labels').displayName
  fmtDateTime: typeof import('@/utils/labels').fmtDateTime
  labelOf: typeof import('@/utils/labels').labelOf
  nameWithId: typeof import('@/utils/labels').nameWithId
  ROUTE_OPTIONS: readonly { value: string; label: string }[]
  FREQUENCY_OPTIONS: readonly { value: string; label: string }[]
  ORDER_ITEM_TYPES: readonly OrderItemType[]
  ORDER_ITEM_TYPE_LABELS: Record<OrderItemType, string>
  orderItemTypeLabel: (type: string) => string
  isOrderDraftAction: typeof import('./batchOrderDraft').isOrderDraftAction
  batchDraftSummary: typeof import('./batchOrderDraft').batchDraftSummary
}
