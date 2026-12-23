import { describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  ORDER_ITEM_CATALOG,
  ORDER_ITEM_TYPES,
  ORDER_ITEM_TYPE_LABELS,
  completeOrderItem,
  orderItemTypeLabel,
  suggestOrderItems,
  type OrderItemType,
} from '../components/orders/orderItemCatalog'
import {
  handleOrderItemKeydown,
  resolveItemNameChange,
} from '../components/orders/orderItemInteraction'

const VALID_FREQUENCIES = ['QD', 'BID', 'TID', 'QOD']
const EXPECTED_TYPES: OrderItemType[] = [
  'DRUG', 'LAB', 'EXAM', 'TREATMENT', 'NURSING', 'BED', 'CONSULT',
]
const EXPECTED_LABELS: Record<OrderItemType, string> = {
  DRUG: '药品',
  LAB: '检验',
  EXAM: '检查',
  TREATMENT: '治疗',
  NURSING: '护理',
  BED: '床位',
  CONSULT: '会诊',
}

describe('Order item category coverage behavior', () => {
  it('covers all 7 categories with >=2 unique templates, Chinese labels and unknown type passthrough', () => {
    expect([...ORDER_ITEM_TYPES]).toEqual(EXPECTED_TYPES)
    expect(ORDER_ITEM_TYPE_LABELS).toEqual(EXPECTED_LABELS)
    for (const type of EXPECTED_TYPES) {
      expect(orderItemTypeLabel(type)).toBe(EXPECTED_LABELS[type])
      const rows = ORDER_ITEM_CATALOG.filter((item) => item.itemType === type)
      expect(rows.length).toBeGreaterThanOrEqual(2)
      for (const row of rows) {
        expect(row.itemType).toBe(type)
        expect(VALID_FREQUENCIES).toContain(row.frequencyCode)
        expect(row.unit.trim()).not.toBe('')
        if (type === 'DRUG') {
          expect(['IVGTT', 'IVP', 'IV', 'PO', 'IM', 'SC', 'INH', 'SL']).toContain(row.routeCode)
        } else {
          expect(row.routeCode).toBe('')
          expect(row.highRisk).toBe(false)
          expect(row.skinTestRequired).toBe(false)
        }
      }
    }
    expect(orderItemTypeLabel('UNKNOWN_TYPE')).toBe('UNKNOWN_TYPE')
    expect(orderItemTypeLabel('')).toBe('')
  })

  it('suggestOrderItems filters categories and finds key non-drug templates by name, alias and code', () => {
    expect(suggestOrderItems('血常规')[0]).toMatchObject({ itemName: '血常规', itemType: 'LAB', itemCode: 'LAB-CBC' })
    expect(suggestOrderItems('血象')[0]).toMatchObject({ itemName: '血常规', itemType: 'LAB' })
    expect(suggestOrderItems('LAB-CBC')[0]).toMatchObject({ itemName: '血常规', itemType: 'LAB' })
    expect(suggestOrderItems('胸部CT')[0]).toMatchObject({ itemName: '胸部CT', itemType: 'EXAM' })
    expect(suggestOrderItems('心电图')[0]).toMatchObject({ itemName: '心电图', itemType: 'EXAM' })
    expect(suggestOrderItems('低流量吸氧')[0]).toMatchObject({ itemName: '低流量吸氧', itemType: 'TREATMENT' })
    expect(suggestOrderItems('一级护理')[0]).toMatchObject({ itemName: '一级护理', itemType: 'NURSING' })
    expect(suggestOrderItems('普通床位费')[0]).toMatchObject({ itemName: '普通床位费', itemType: 'BED' })
    expect(suggestOrderItems('心内科会诊')[0]).toMatchObject({ itemName: '心内科会诊', itemType: 'CONSULT' })

    const nursingOnly = suggestOrderItems('护理', 10, 'NURSING')
    expect(nursingOnly.length).toBeGreaterThanOrEqual(2)
    expect(nursingOnly.every((item) => item.itemType === 'NURSING')).toBe(true)
    expect(suggestOrderItems('护理', 10, 'DRUG')).toEqual([])
    expect(suggestOrderItems('头孢', 8, 'LAB')).toEqual([])
    expect(suggestOrderItems('头孢', 8, 'DRUG')[0].itemName).toContain('头孢')
    expect(suggestOrderItems('血液', 10, 'LAB').every((item) => item.itemType === 'LAB')).toBe(true)
    expect(suggestOrderItems('   ', 8, 'LAB')).toEqual([])
    expect(suggestOrderItems('血常规', 0, 'LAB')).toEqual([])
  })

  it('completeOrderItem returns the right category and defaults for all 7 categories and custom heuristics', () => {
    const cases: Array<[string, OrderItemType, string]> = [
      ['注射用头孢呋辛钠', 'DRUG', 'IVGTT'],
      ['血常规', 'LAB', ''],
      ['胸部CT', 'EXAM', ''],
      ['低流量吸氧', 'TREATMENT', ''],
      ['一级护理', 'NURSING', ''],
      ['普通床位费', 'BED', ''],
      ['心内科会诊', 'CONSULT', ''],
    ]
    for (const [keyword, type, route] of cases) {
      const completion = completeOrderItem(keyword)
      expect(completion.source).toBe('catalog')
      expect(completion.itemType).toBe(type)
      expect(completion.routeCode).toBe(route)
      expect(VALID_FREQUENCIES).toContain(completion.frequencyCode)
      if (type !== 'DRUG') {
        expect(completion.highRisk).toBe(false)
        expect(completion.skinTestRequired).toBe(false)
      }
    }

    const customLab = completeOrderItem('测试化验')
    expect(customLab).toMatchObject({ itemType: 'LAB', routeCode: '', source: 'heuristic' })
    expect(VALID_FREQUENCIES).toContain(customLab.frequencyCode)
    expect(customLab.itemCode).toMatch(/^ORD-[A-Z0-9]+$/)

    const customTreatment = completeOrderItem('测试换药')
    expect(customTreatment).toMatchObject({ itemType: 'TREATMENT', routeCode: '', source: 'heuristic' })

    const customConsult = completeOrderItem('测试会诊')
    expect(customConsult).toMatchObject({ itemType: 'CONSULT', routeCode: '', source: 'heuristic' })

    const customNursing = completeOrderItem('测试翻身拍背')
    expect(customNursing).toMatchObject({ itemType: 'NURSING', routeCode: '', source: 'heuristic' })

    const customExam = completeOrderItem('测试磁共振')
    expect(customExam).toMatchObject({ itemType: 'EXAM', routeCode: '', source: 'heuristic' })

    const forced = completeOrderItem('测试自制项目', 8, 'NURSING')
    expect(forced).toMatchObject({ itemType: 'NURSING', routeCode: '', source: 'heuristic' })
    expect(forced.highRisk).toBe(false)
    expect(forced.skinTestRequired).toBe(false)

    // 类别限定模板匹配：不会把药品/其他类别模板带入当前类别
    expect(completeOrderItem('心电图', 8, 'EXAM')).toMatchObject({ itemType: 'EXAM', routeCode: '', source: 'catalog' })
    expect(completeOrderItem('测试口服片', 8, 'DRUG')).toMatchObject({ itemType: 'DRUG', routeCode: 'PO' })

    // 既有药物自定义项仍推导为 DRUG
    expect(completeOrderItem('测试雾化吸入液')).toMatchObject({ itemType: 'DRUG', routeCode: 'INH' })
    expect(completeOrderItem('测试皮下注射用液')).toMatchObject({ itemType: 'DRUG', routeCode: 'SC' })
  })

  it('passes itemType through interaction helpers and keeps UI category wiring intact', () => {
    const labCompletion = resolveItemNameChange('血常规', 'LAB')
    expect(labCompletion.completion).toMatchObject({ itemType: 'LAB', itemCode: 'LAB-CBC' })
    expect(resolveItemNameChange('血常规', 'DRUG').completion).toBeNull()
    expect(resolveItemNameChange('血象', 'LAB').completion).toBeNull()

    const preventDefault = vi.fn()
    const tab = handleOrderItemKeydown(
      { key: 'Tab', preventDefault },
      {
        itemName: '测试化验',
        suggestions: [],
        highlightedIndex: 0,
        itemType: 'LAB',
      },
    )
    expect(tab.action).toBe('complete')
    expect(tab.completion).toMatchObject({ itemType: 'LAB', routeCode: '', source: 'heuristic' })
    expect(preventDefault).toHaveBeenCalledTimes(1)

    const view = readFileSync(resolve(__dirname, '../views/OrderManagementView.vue'), 'utf8')
    expect(view).toContain('项目类别')
    expect(view).toContain('ORDER_ITEM_TYPES')
    expect(view).toContain('ORDER_ITEM_TYPE_LABELS')
    expect(view).toContain("itemType !== 'DRUG'")
    expect(view).toContain('非药品项目不适用')
    expect(view).toMatch(/suggestOrderItems\([^)]*itemType/)
    expect(view).toMatch(/completeOrderItem\([^)]*itemType/)
    expect(view).toContain('resolveItemNameChange(value, itemType)')
    expect(view).toContain('itemType: currentItemType()')
    expect(view).toContain('orderItemTypeLabel(item.itemType)')
    expect(view).toContain('orderItemTypeLabel(itemCompletionPreview.itemType)')
  })
})
