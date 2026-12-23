import {
  ORDER_ITEM_CATALOG,
  completeOrderItem,
  type OrderItemCompletion,
  type OrderItemTemplate,
  type OrderItemType,
} from './orderItemCatalog'

export interface OrderItemKeyEventLike {
  key: string
  isComposing?: boolean
  keyCode?: number
  preventDefault: () => void
}

export interface OrderItemKeyContext {
  itemName: string
  suggestions: readonly OrderItemTemplate[]
  highlightedIndex: number
  itemType?: OrderItemType
}

export type OrderItemKeyAction =
  | 'none'
  | 'complete'
  | 'apply-suggestion'
  | 'move-highlight'
  | 'close'

export interface OrderItemKeyOutcome {
  action: OrderItemKeyAction
  highlightedIndex: number
  completion: OrderItemCompletion | null
  closeSuggestions: boolean
  prevented: boolean
}

export function isImeComposing(event: Pick<OrderItemKeyEventLike, 'isComposing' | 'keyCode'>): boolean {
  return Boolean(event.isComposing) || event.keyCode === 229
}

/**
 * 同步自动补全仅允许命中完整药品全名或唯一项目编码；
 * 别名/简称只进入候选列表，必须由 Tab/Enter/点击显式确认，避免连续输入被中途改写。
 */
export function isSyncAutoCompletionKeyword(
  keyword: string,
  itemType?: OrderItemType,
): boolean {
  const normalized = (keyword ?? '').trim().toLowerCase()
  if (!normalized) {
    return false
  }
  const catalog = itemType
    ? ORDER_ITEM_CATALOG.filter((template) => template.itemType === itemType)
    : ORDER_ITEM_CATALOG
  const exactNames = catalog.filter(
    (template) => template.itemName.trim().toLowerCase() === normalized,
  )
  if (exactNames.length === 1) {
    return true
  }
  const exactCodes = catalog.filter(
    (template) => template.itemCode.trim().toLowerCase() === normalized,
  )
  return exactCodes.length === 1
}

export interface OrderItemNameChangeDecision {
  completion: OrderItemCompletion | null
  clearItemCode: boolean
}

export function resolveItemNameChange(
  keyword: string,
  itemType?: OrderItemType,
): OrderItemNameChangeDecision {
  const trimmed = (keyword ?? '').trim()
  if (!trimmed) {
    return { completion: null, clearItemCode: true }
  }
  if (!isSyncAutoCompletionKeyword(trimmed, itemType)) {
    return { completion: null, clearItemCode: false }
  }
  const completion = completeOrderItem(trimmed, 8, itemType)
  return {
    completion: completion.source === 'none' ? null : completion,
    clearItemCode: false,
  }
}

function normalizedHighlight(index: number, total: number): number {
  if (total <= 0) {
    return 0
  }
  return Math.min(Math.max(index, 0), total - 1)
}

export function handleOrderItemKeydown(
  event: OrderItemKeyEventLike,
  context: OrderItemKeyContext,
): OrderItemKeyOutcome {
  const suggestions = context.suggestions
  const safeIndex = normalizedHighlight(context.highlightedIndex, suggestions.length)
  const base: OrderItemKeyOutcome = {
    action: 'none',
    highlightedIndex: safeIndex,
    completion: null,
    closeSuggestions: false,
    prevented: false,
  }
  // 中文输入法组合态绝不拦截按键、不关闭候选、不应用补全。
  if (isImeComposing(event)) {
    return base
  }
  if (event.key === 'Tab') {
    const keyword = context.itemName ?? ''
    if (!keyword.trim()) {
      return base
    }
    const completion = completeOrderItem(keyword, 8, context.itemType)
    if (completion.source === 'none') {
      return base
    }
    event.preventDefault()
    return {
      ...base,
      action: 'complete',
      completion,
      closeSuggestions: true,
      prevented: true,
    }
  }
  if (event.key === 'Enter') {
    if (suggestions.length > 0) {
      const selected = suggestions[safeIndex] ?? suggestions[0]
      const completion = completeOrderItem(selected.itemName, 8, context.itemType)
      if (completion.source === 'none') {
        return base
      }
      event.preventDefault()
      return {
        ...base,
        action: 'apply-suggestion',
        completion,
        closeSuggestions: true,
        prevented: true,
      }
    }
    const keyword = context.itemName ?? ''
    if (!keyword.trim()) {
      return base
    }
    const completion = completeOrderItem(keyword, 8, context.itemType)
    if (completion.source === 'none') {
      return base
    }
    event.preventDefault()
    return {
      ...base,
      action: 'complete',
      completion,
      closeSuggestions: true,
      prevented: true,
    }
  }
  if (event.key === 'ArrowDown') {
    if (suggestions.length === 0) {
      return base
    }
    event.preventDefault()
    return {
      ...base,
      action: 'move-highlight',
      highlightedIndex: (safeIndex + 1) % suggestions.length,
      prevented: true,
    }
  }
  if (event.key === 'ArrowUp') {
    if (suggestions.length === 0) {
      return base
    }
    event.preventDefault()
    return {
      ...base,
      action: 'move-highlight',
      highlightedIndex: (safeIndex - 1 + suggestions.length) % suggestions.length,
      prevented: true,
    }
  }
  if (event.key === 'Escape') {
    return {
      ...base,
      action: 'close',
      closeSuggestions: true,
    }
  }
  return base
}
