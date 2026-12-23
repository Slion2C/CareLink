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
  'DRUG', 'LAB', 'EXAM', 'TREATMENT', 'NURSING', 'CONSULT',
]
const EXPECTED_LABELS: Record<OrderItemType, string> = {
  DRUG: '药品',
  LAB: '检验',
  EXAM: '检查',
  TREATMENT: '治疗',
  NURSING: '护理',
  CONSULT: '会诊',
}

describe('Order item category coverage behavior', () => {
  it('covers 6 doctor-orderable categories with >=2 unique templates and no BED category/templates', () => {
    expect([...ORDER_ITEM_TYPES]).toEqual(EXPECTED_TYPES)
    expect(ORDER_ITEM_TYPES).not.toContain('BED')
    expect(Object.keys(ORDER_ITEM_TYPE_LABELS)).toEqual(EXPECTED_TYPES)
    expect(ORDER_ITEM_TYPE_LABELS).toEqual(EXPECTED_LABELS)
    expect(ORDER_ITEM_TYPE_LABELS).not.toHaveProperty('BED')
    expect(ORDER_ITEM_CATALOG).toHaveLength(50)
    expect(ORDER_ITEM_CATALOG.some((item) => (item.itemType as string) === 'BED')).toBe(false)
    expect(ORDER_ITEM_CATALOG.some((item) => /床位/.test(item.itemName))).toBe(false)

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

  it('suggestOrderItems filters categories, finds key non-drug items and never suggests BED items', () => {
    expect(suggestOrderItems('血常规')[0]).toMatchObject({ itemName: '血常规', itemType: 'LAB', itemCode: 'LAB-CBC' })
    expect(suggestOrderItems('血象')[0]).toMatchObject({ itemName: '血常规', itemType: 'LAB' })
    expect(suggestOrderItems('LAB-CBC')[0]).toMatchObject({ itemName: '血常规', itemType: 'LAB' })
    expect(suggestOrderItems('胸部CT')[0]).toMatchObject({ itemName: '胸部CT', itemType: 'EXAM' })
    expect(suggestOrderItems('心电图')[0]).toMatchObject({ itemName: '心电图', itemType: 'EXAM' })
    expect(suggestOrderItems('低流量吸氧')[0]).toMatchObject({ itemName: '低流量吸氧', itemType: 'TREATMENT' })
    expect(suggestOrderItems('一级护理')[0]).toMatchObject({ itemName: '一级护理', itemType: 'NURSING' })
    expect(suggestOrderItems('心内科会诊')[0]).toMatchObject({ itemName: '心内科会诊', itemType: 'CONSULT' })

    // 床位不在医生开立医嘱候选中
    expect(suggestOrderItems('床位')).toEqual([])
    expect(suggestOrderItems('床位费')).toEqual([])
    expect(suggestOrderItems('普通床位费')).toEqual([])
    expect(suggestOrderItems('重症监护床位费')).toEqual([])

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

  it('completeOrderItem returns the right 6 categories and none fallback for bed items', () => {
    const cases: Array<[string, OrderItemType, string]> = [
      ['注射用头孢呋辛钠', 'DRUG', 'IVGTT'],
      ['血常规', 'LAB', ''],
      ['胸部CT', 'EXAM', ''],
      ['低流量吸氧', 'TREATMENT', ''],
      ['一级护理', 'NURSING', ''],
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

    for (const keyword of ['床位', '床位费', '普通床位费', '重症监护床位费']) {
      const bed = completeOrderItem(keyword)
      expect(bed.source).toBe('none')
      expect(bed.itemCode).toBe('')
      expect(bed.itemName).toBe('')
      expect(bed.routeCode).toBe('')
      expect(bed.frequencyCode).toBe('')
      expect(bed.unitPrice).toBe(0)
      expect(bed.durationDays).toBe(1)
      expect(bed.highRisk).toBe(false)
      expect(bed.skinTestRequired).toBe(false)
      expect(bed.itemType).not.toBe('BED')
      expect(completeOrderItem(keyword, 8, 'NURSING')).toMatchObject({
        source: 'none',
        itemCode: '',
        itemType: 'NURSING',
      })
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

    expect(completeOrderItem('心电图', 8, 'EXAM')).toMatchObject({ itemType: 'EXAM', routeCode: '', source: 'catalog' })
    expect(completeOrderItem('测试口服片', 8, 'DRUG')).toMatchObject({ itemType: 'DRUG', routeCode: 'PO' })
    expect(completeOrderItem('测试雾化吸入液')).toMatchObject({ itemType: 'DRUG', routeCode: 'INH' })
    expect(completeOrderItem('测试皮下注射用液')).toMatchObject({ itemType: 'DRUG', routeCode: 'SC' })
  })

  it('passes itemType through interaction helpers and keeps 6-category UI wiring without BED', () => {
    const labCompletion = resolveItemNameChange('血常规', 'LAB')
    expect(labCompletion.completion).toMatchObject({ itemType: 'LAB', itemCode: 'LAB-CBC' })
    expect(resolveItemNameChange('血常规', 'DRUG').completion).toBeNull()
    expect(resolveItemNameChange('血象', 'LAB').completion).toBeNull()
    expect(resolveItemNameChange('床位', 'DRUG').completion).toBeNull()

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

    const bedPrevent = vi.fn()
    const bedTab = handleOrderItemKeydown(
      { key: 'Tab', preventDefault: bedPrevent },
      {
        itemName: '普通床位费',
        suggestions: [],
        highlightedIndex: 0,
        itemType: 'DRUG',
      },
    )
    expect(bedTab.action).toBe('none')
    expect(bedPrevent).not.toHaveBeenCalled()

    const view = readFileSync(resolve(__dirname, '../views/OrderManagementView.vue'), 'utf8')
    expect(view).toContain('项目类别')
    expect(view).toContain('ORDER_ITEM_TYPES')
    expect(view).toContain('ORDER_ITEM_TYPE_LABELS')
    expect(view).not.toContain("'BED'")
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
