import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  ORDER_ITEM_CATALOG,
  completeOrderItem,
  suggestOrderItems,
} from '../components/orders/orderItemCatalog'
import type { OrderItemTemplate } from '../components/orders/orderItemCatalog'

/**
 * AGY 住院医嘱开立：项目名称 Tab 补全、编号自动回填、途径/频次医学常识推导契约测试
 * （严禁编码实现方删改断言）。
 */

const LONG_FREQUENCY_CODES = ['QD', 'BID', 'TID', 'QOD']
const ROUTE_CODES = ['IVGTT', 'IVP', 'IV', 'PO', 'IM', 'SC', 'INH', 'SL']

function findTemplate(name: string): OrderItemTemplate {
  const found = ORDER_ITEM_CATALOG.find((item) => item.itemName === name)
  expect(found, `catalog missing ${name}`).toBeTruthy()
  return found as OrderItemTemplate
}

describe('Order Item Completion Contract', () => {
  it('catalog exposes >=12 unique valid templates with medical route/frequency defaults', () => {
    expect(ORDER_ITEM_CATALOG.length).toBeGreaterThanOrEqual(12)
    const codes = new Set(ORDER_ITEM_CATALOG.map((item) => item.itemCode))
    const names = new Set(ORDER_ITEM_CATALOG.map((item) => item.itemName))
    expect(codes.size).toBe(ORDER_ITEM_CATALOG.length)
    expect(names.size).toBe(ORDER_ITEM_CATALOG.length)
    for (const item of ORDER_ITEM_CATALOG) {
      expect(item.itemCode.trim()).not.toBe('')
      expect(item.itemName.trim()).not.toBe('')
      if (item.itemType === 'DRUG') {
        expect(ROUTE_CODES).toContain(item.routeCode)
      } else {
        expect(item.routeCode).toBe('')
      }
      expect(LONG_FREQUENCY_CODES).toContain(item.frequencyCode)
      expect(item.unit.trim()).not.toBe('')
      expect(item.unitPrice).toBeGreaterThanOrEqual(0)
      expect(item.durationDays).toBeGreaterThanOrEqual(1)
      expect(Array.isArray(item.aliases)).toBe(true)
    }

    // 关键代表项目覆盖：静脉滴注/口服/皮下/雾化与频次医学常识
    expect(findTemplate('注射用头孢呋辛钠')).toMatchObject({
      routeCode: 'IVGTT',
      frequencyCode: 'BID',
      skinTestRequired: true,
    })
    expect(findTemplate('阿司匹林肠溶片')).toMatchObject({ routeCode: 'PO', frequencyCode: 'QD' })
    expect(findTemplate('奥美拉唑肠溶胶囊')).toMatchObject({ routeCode: 'PO', frequencyCode: 'QD' })
    expect(findTemplate('盐酸二甲双胍片')).toMatchObject({ routeCode: 'PO', frequencyCode: 'BID' })
    expect(findTemplate('低分子肝素钙注射液')).toMatchObject({
      routeCode: 'SC',
      frequencyCode: 'QD',
      highRisk: true,
    })
    expect(findTemplate('吸入用布地奈德混悬液')).toMatchObject({
      routeCode: 'INH',
      frequencyCode: 'BID',
    })
  })

  it('suggestOrderItems matches name, alias and code with ranking and limit', () => {
    const ceph = suggestOrderItems('头孢')
    expect(ceph.length).toBeGreaterThanOrEqual(1)
    expect(ceph[0].itemName).toContain('头孢')

    const byAlias = suggestOrderItems('二甲双胍')
    expect(byAlias[0].itemName).toBe('盐酸二甲双胍片')

    const byCode = suggestOrderItems('XY-H115')
    expect(byCode[0].itemName).toBe('盐酸奥司他韦胶囊')

    const limited = suggestOrderItems('注射液', 2)
    expect(limited.length).toBeLessThanOrEqual(2)
    expect(suggestOrderItems('   ')).toEqual([])
    expect(suggestOrderItems('不存在的项目xyz')).toEqual([])
  })

  it('completeOrderItem fills itemCode and route/frequency from matched template', () => {
    const cefuroxime = completeOrderItem('注射用头孢呋辛钠')
    expect(cefuroxime.source).toBe('catalog')
    expect(cefuroxime.itemName).toBe('注射用头孢呋辛钠')
    expect(cefuroxime.itemCode).toBe(findTemplate('注射用头孢呋辛钠').itemCode)
    expect(cefuroxime.routeCode).toBe('IVGTT')
    expect(cefuroxime.frequencyCode).toBe('BID')
    expect(cefuroxime.skinTestRequired).toBe(true)
    expect(cefuroxime.unit).toBe(findTemplate('注射用头孢呋辛钠').unit)
    expect(cefuroxime.unitPrice).toBe(findTemplate('注射用头孢呋辛钠').unitPrice)
    expect(cefuroxime.durationDays).toBe(findTemplate('注射用头孢呋辛钠').durationDays)

    const aspirin = completeOrderItem('阿司匹林')
    expect(aspirin.source).toBe('catalog')
    expect(aspirin.itemName).toBe('阿司匹林肠溶片')
    expect(aspirin.itemCode).toBe(findTemplate('阿司匹林肠溶片').itemCode)
    expect(aspirin.routeCode).toBe('PO')
    expect(aspirin.frequencyCode).toBe('QD')

    const heparin = completeOrderItem('低分子肝素')
    expect(heparin.routeCode).toBe('SC')
    expect(heparin.frequencyCode).toBe('QD')
    expect(heparin.highRisk).toBe(true)
  })

  it('completeOrderItem infers route/frequency by medical common sense for custom items and generates deterministic code', () => {
    const oral = completeOrderItem('测试口服片')
    expect(oral.source).toBe('heuristic')
    expect(oral.routeCode).toBe('PO')
    expect(LONG_FREQUENCY_CODES).toContain(oral.frequencyCode)
    expect(oral.itemCode).toMatch(/^ORD-[A-Z0-9]+$/)

    const injection = completeOrderItem('测试注射液')
    expect(injection.routeCode).toBe('IVGTT')
    expect(LONG_FREQUENCY_CODES).toContain(injection.frequencyCode)
    expect(injection.itemCode).toMatch(/^ORD-[A-Z0-9]+$/)

    const nebulized = completeOrderItem('测试雾化吸入液')
    expect(nebulized.routeCode).toBe('INH')
    expect(LONG_FREQUENCY_CODES).toContain(nebulized.frequencyCode)

    const subcutaneous = completeOrderItem('测试皮下注射用液')
    expect(subcutaneous.routeCode).toBe('SC')

    // 同一自定义名称生成的编号必须稳定一致
    expect(completeOrderItem('测试口服片').itemCode).toBe(oral.itemCode)

    const empty = completeOrderItem('   ')
    expect(empty.source).toBe('none')
    expect(empty.itemCode).toBe('')
  })

  it('OrderManagementView integrates Tab completion, auto-filled code and medical defaults', () => {
    const view = readFileSync(
      resolve(__dirname, '../views/OrderManagementView.vue'),
      'utf8',
    )
    expect(view).toContain('suggestOrderItems')
    expect(view).toContain('completeOrderItem')
    expect(view).toContain('preventDefault')
    expect(view.toLowerCase()).toContain('tab')
    expect(view).toContain('补全')
    expect(view).toContain('项目名称')
    expect(view).toContain('项目编码')
    expect(view).toContain('IVGTT')
    expect(view).toContain('QOD')
    // 保留既有开立与拆分预览能力
    expect(view).toContain('拆分预览')
    expect(view).toContain('正式开立并提交')
    expect(view).toContain('createFormal')
  })
})
