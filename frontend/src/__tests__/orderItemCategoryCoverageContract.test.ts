import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  ORDER_ITEM_CATALOG,
  ORDER_ITEM_TYPES,
  ORDER_ITEM_TYPE_LABELS,
  completeOrderItem,
  orderItemTypeLabel,
  suggestOrderItems,
} from '../components/orders/orderItemCatalog'

/**
 * AGY 住院医嘱项目名称类别覆盖契约测试：
 * 覆盖后端 OrderRules.ITEM_TYPES 全部 7 类（DRUG/LAB/EXAM/TREATMENT/NURSING/BED/CONSULT）。
 * 严禁编码实现方删改断言。
 */

const BACKEND_ITEM_TYPES = ['DRUG', 'LAB', 'EXAM', 'TREATMENT', 'NURSING', 'BED', 'CONSULT']
const LONG_FREQUENCY_CODES = ['QD', 'BID', 'TID', 'QOD']
const DRUG_ROUTE_CODES = ['IVGTT', 'IVP', 'IV', 'PO', 'IM', 'SC', 'INH', 'SL']
const CATEGORY_LABELS: Record<string, string> = {
  DRUG: '药品',
  LAB: '检验',
  EXAM: '检查',
  TREATMENT: '治疗',
  NURSING: '护理',
  BED: '床位',
  CONSULT: '会诊',
}

describe('Order Item Category Coverage Contract', () => {
  it('covers all 7 backend item types with Chinese labels and >=2 templates per category', () => {
    expect([...ORDER_ITEM_TYPES]).toEqual(BACKEND_ITEM_TYPES)
    expect(ORDER_ITEM_TYPE_LABELS).toEqual(CATEGORY_LABELS)
    for (const type of BACKEND_ITEM_TYPES) {
      expect(orderItemTypeLabel(type)).toBe(CATEGORY_LABELS[type])
    }
    expect(orderItemTypeLabel('UNKNOWN_TYPE')).toBe('UNKNOWN_TYPE')

    for (const type of BACKEND_ITEM_TYPES) {
      const rows = ORDER_ITEM_CATALOG.filter((item) => item.itemType === type)
      expect(rows.length, `category ${type} template count`).toBeGreaterThanOrEqual(2)
    }
    const codes = new Set(ORDER_ITEM_CATALOG.map((item) => item.itemCode))
    const names = new Set(ORDER_ITEM_CATALOG.map((item) => item.itemName))
    expect(codes.size).toBe(ORDER_ITEM_CATALOG.length)
    expect(names.size).toBe(ORDER_ITEM_CATALOG.length)
  })

  it('drug templates carry valid route/frequency while non-drug templates use empty route and valid frequency', () => {
    for (const item of ORDER_ITEM_CATALOG) {
      expect(BACKEND_ITEM_TYPES).toContain(item.itemType)
      expect(LONG_FREQUENCY_CODES).toContain(item.frequencyCode)
      if (item.itemType === 'DRUG') {
        expect(DRUG_ROUTE_CODES).toContain(item.routeCode)
      } else {
        expect(item.routeCode).toBe('')
        expect(item.highRisk).toBe(false)
        expect(item.skinTestRequired).toBe(false)
      }
      expect(item.unit.trim()).not.toBe('')
      expect(item.unitPrice).toBeGreaterThanOrEqual(0)
      expect(item.durationDays).toBeGreaterThanOrEqual(1)
    }
  })

  it('suggestOrderItems supports category filter and finds non-drug items by name/alias/code', () => {
    const lab = suggestOrderItems('血常规')
    expect(lab[0]).toMatchObject({ itemName: '血常规', itemType: 'LAB' })
    expect(suggestOrderItems('胸部CT')[0]).toMatchObject({ itemType: 'EXAM' })
    expect(suggestOrderItems('低流量吸氧')[0]).toMatchObject({ itemType: 'TREATMENT' })
    expect(suggestOrderItems('一级护理')[0]).toMatchObject({ itemType: 'NURSING' })
    expect(suggestOrderItems('普通床位费')[0]).toMatchObject({ itemType: 'BED' })
    expect(suggestOrderItems('心内科会诊')[0]).toMatchObject({ itemType: 'CONSULT' })

    const nursingOnly = suggestOrderItems('护理', 10, 'NURSING')
    expect(nursingOnly.length).toBeGreaterThanOrEqual(2)
    expect(nursingOnly.every((item) => item.itemType === 'NURSING')).toBe(true)
    expect(suggestOrderItems('护理', 10, 'DRUG')).toEqual([])
    expect(suggestOrderItems('头孢', 8, 'DRUG')[0].itemName).toContain('头孢')
    expect(suggestOrderItems('头孢', 8, 'LAB')).toEqual([])
    expect(suggestOrderItems('LAB-CBC')[0]).toMatchObject({ itemName: '血常规', itemType: 'LAB' })
  })

  it('completeOrderItem returns correct itemType and category defaults for all categories', () => {
    const lab = completeOrderItem('血常规')
    expect(lab).toMatchObject({ itemType: 'LAB', itemCode: 'LAB-CBC', routeCode: '', source: 'catalog' })
    expect(LONG_FREQUENCY_CODES).toContain(lab.frequencyCode)

    const exam = completeOrderItem('胸部CT')
    expect(exam).toMatchObject({ itemType: 'EXAM', routeCode: '', source: 'catalog' })
    expect(LONG_FREQUENCY_CODES).toContain(exam.frequencyCode)

    const treatment = completeOrderItem('低流量吸氧')
    expect(treatment).toMatchObject({ itemType: 'TREATMENT', routeCode: '', source: 'catalog' })

    const nursing = completeOrderItem('一级护理')
    expect(nursing).toMatchObject({ itemType: 'NURSING', routeCode: '', source: 'catalog' })

    const bed = completeOrderItem('普通床位费')
    expect(bed).toMatchObject({ itemType: 'BED', routeCode: '', source: 'catalog' })

    const consult = completeOrderItem('心内科会诊')
    expect(consult).toMatchObject({ itemType: 'CONSULT', routeCode: '', source: 'catalog' })

    // 自定义非药品项目按医疗关键词推导类别
    const customLab = completeOrderItem('测试化验')
    expect(customLab).toMatchObject({ itemType: 'LAB', routeCode: '', source: 'heuristic' })
    expect(LONG_FREQUENCY_CODES).toContain(customLab.frequencyCode)
    expect(customLab.itemCode).toMatch(/^ORD-[A-Z0-9]+$/)

    const customTreatment = completeOrderItem('测试换药')
    expect(customTreatment).toMatchObject({ itemType: 'TREATMENT', routeCode: '', source: 'heuristic' })

    const customConsult = completeOrderItem('测试会诊')
    expect(customConsult.itemType).toBe('CONSULT')

    // 指定类别时，未知项目归入该类别
    const forced = completeOrderItem('测试自制项目', 8, 'NURSING')
    expect(forced).toMatchObject({ itemType: 'NURSING', routeCode: '', source: 'heuristic' })
  })

  it('OrderManagementView exposes category selector, filters by category and hides route for non-drug items', () => {
    const view = readFileSync(
      resolve(__dirname, '../views/OrderManagementView.vue'),
      'utf8',
    )
    expect(view).toContain('ORDER_ITEM_TYPES')
    expect(view).toContain('ORDER_ITEM_TYPE_LABELS')
    expect(view).toContain('项目类别')
    expect(view).toContain('itemType')
    expect(view).toContain('LAB')
    expect(view).toContain('EXAM')
    expect(view).toContain('TREATMENT')
    expect(view).toContain('NURSING')
    expect(view).toContain('BED')
    expect(view).toContain('CONSULT')
    // 按当前类别过滤候选并传给补全
    expect(view).toMatch(/suggestOrderItems\([^)]*itemType/)
    expect(view).toMatch(/completeOrderItem\([^)]*itemType/)
    // 非药品项目禁用/不适用给药途径
    expect(view).toContain("itemType !== 'DRUG'")
    expect(view).toContain('不适用')
    // 仍保留既有 Tab 补全与频次合法值
    expect(view).toContain('QOD')
    expect(view).toContain('preventDefault')
  })
})
