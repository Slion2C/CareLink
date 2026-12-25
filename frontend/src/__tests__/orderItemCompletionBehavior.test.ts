import { describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  ORDER_ITEM_CATALOG,
  ORDER_ITEM_TYPES,
  ORDER_ITEM_TYPE_LABELS,
  completeOrderItem,
  suggestOrderItems,
} from '../components/orders/orderItemCatalog'
import {
  handleOrderItemKeydown,
  resolveItemNameChange,
} from '../components/orders/orderItemInteraction'

const VALID_ROUTES = ['IVGTT', 'IVP', 'IV', 'PO', 'IM', 'SC', 'INH', 'SL']
const VALID_FREQUENCIES = ['QD', 'BID', 'TID', 'QOD']

describe('Order item completion behavior', () => {
  it('suggests templates by Chinese name, alias and code with ranking, limit and empty handling', () => {
    expect(suggestOrderItems('头孢')[0].itemName).toContain('头孢')
    expect(suggestOrderItems('二甲双胍')[0].itemName).toBe('盐酸二甲双胍片')
    expect(suggestOrderItems('XY-H115')[0].itemName).toBe('盐酸奥司他韦胶囊')
    expect(suggestOrderItems('阿司匹林')[0].itemName).toBe('阿司匹林肠溶片')
    expect(suggestOrderItems('布地奈德')[0].itemName).toBe('吸入用布地奈德混悬液')
    expect(suggestOrderItems('低分子肝素')[0].itemName).toBe('低分子肝素钙注射液')

    // 精确匹配优先于包含匹配
    const injections = suggestOrderItems('注射液', 3)
    expect(injections.length).toBeLessThanOrEqual(3)
    expect(suggestOrderItems('注射液', 0)).toEqual([])
    expect(suggestOrderItems('   ')).toEqual([])
    expect(suggestOrderItems('不存在的项目xyz')).toEqual([])

    const exactCode = suggestOrderItems('xy-tb101')
    expect(exactCode).toHaveLength(1)
    expect(exactCode[0].itemName).toBe('注射用头孢呋辛钠')
  })

  it('completes catalog aliases to full names and fills code, route, frequency and medical flags', () => {
    const cefuroxime = completeOrderItem('头孢呋辛')
    expect(cefuroxime).toMatchObject({
      source: 'catalog',
      itemName: '注射用头孢呋辛钠',
      routeCode: 'IVGTT',
      frequencyCode: 'BID',
      skinTestRequired: true,
    })
    expect(cefuroxime.itemCode).toBe('XY-TB101')

    const aspirin = completeOrderItem('阿司匹林')
    expect(aspirin).toMatchObject({
      source: 'catalog',
      itemName: '阿司匹林肠溶片',
      routeCode: 'PO',
      frequencyCode: 'QD',
    })

    const heparin = completeOrderItem('低分子肝素')
    expect(heparin).toMatchObject({
      source: 'catalog',
      itemName: '低分子肝素钙注射液',
      routeCode: 'SC',
      frequencyCode: 'QD',
      highRisk: true,
    })

    const oseltamivir = completeOrderItem('XY-H115')
    expect(oseltamivir).toMatchObject({
      source: 'catalog',
      itemName: '盐酸奥司他韦胶囊',
      routeCode: 'PO',
      frequencyCode: 'BID',
    })
  })

  it('infers route/frequency/unit and deterministic ORD code for custom items', () => {
    const oral = completeOrderItem('测试口服片')
    expect(oral).toMatchObject({
      source: 'heuristic',
      itemName: '测试口服片',
      routeCode: 'PO',
      unit: '片',
      durationDays: 1,
      unitPrice: 0,
    })
    expect(VALID_FREQUENCIES).toContain(oral.frequencyCode)
    expect(oral.itemCode).toMatch(/^ORD-[A-Z0-9]+$/)
    expect(completeOrderItem('测试口服片').itemCode).toBe(oral.itemCode)

    const ivgtt = completeOrderItem('测试注射液')
    expect(ivgtt.source).toBe('heuristic')
    expect(ivgtt.routeCode).toBe('IVGTT')
    expect(ivgtt.unit).toBe('支')
    expect(VALID_FREQUENCIES).toContain(ivgtt.frequencyCode)

    const nebulized = completeOrderItem('测试雾化吸入液')
    expect(nebulized.source).toBe('heuristic')
    expect(nebulized.routeCode).toBe('INH')
    expect(nebulized.frequencyCode).toBe('BID')
    expect(nebulized.unit).toBe('支')

    const subcutaneous = completeOrderItem('测试皮下注射用液')
    expect(subcutaneous.routeCode).toBe('SC')
    expect(subcutaneous.frequencyCode).toBe('BID')
    expect(subcutaneous.unit).toBe('支')

    const capsule = completeOrderItem('测试胶囊')
    expect(capsule.unit).toBe('粒')
    expect(capsule.routeCode).toBe('PO')

    const powder = completeOrderItem('测试颗粒')
    expect(powder.unit).toBe('袋')

    const penicillin = completeOrderItem('测试青霉素')
    expect(penicillin.skinTestRequired).toBe(true)
    expect(penicillin.frequencyCode).toBe('BID')

    const ivPush = completeOrderItem('测试静推液')
    expect(ivPush.routeCode).toBe('IVP')
    const intramuscular = completeOrderItem('测试肌注液')
    expect(intramuscular.routeCode).toBe('IM')
    const sublingual = completeOrderItem('测试舌下含服片')
    expect(sublingual.routeCode).toBe('SL')
    const alternateDay = completeOrderItem('测试隔日口服片')
    expect(alternateDay.frequencyCode).toBe('QOD')

    const empty = completeOrderItem('   ')
    expect(empty).toEqual({
      itemType: 'DRUG',
      itemName: '',
      itemCode: '',
      routeCode: '',
      frequencyCode: '',
      unit: '',
      unitPrice: 0,
      durationDays: 1,
      highRisk: false,
      skinTestRequired: false,
      source: 'none',
    })
  })

  it('keeps all catalog and inferred items on supported long-order routes/frequencies and preserves UI completion wiring', () => {
    expect(ORDER_ITEM_CATALOG).toHaveLength(50)
    expect([...ORDER_ITEM_TYPES]).toEqual(['DRUG', 'LAB', 'EXAM', 'TREATMENT', 'NURSING', 'CONSULT'])
    expect((ORDER_ITEM_TYPES as readonly string[])).not.toContain('BED')
    expect(Object.keys(ORDER_ITEM_TYPE_LABELS)).not.toContain('BED')
    expect(ORDER_ITEM_CATALOG.some((item) => (item.itemType as string) === 'BED' || item.itemName.includes('床位')))
      .toBe(false)
    for (const template of ORDER_ITEM_CATALOG) {
      if (template.itemType === 'DRUG') {
        expect(VALID_ROUTES).toContain(template.routeCode)
      } else {
        expect(template.routeCode).toBe('')
      }
      expect(VALID_FREQUENCIES).toContain(template.frequencyCode)
      const completed = completeOrderItem(template.itemName)
      expect(completed.source).toBe('catalog')
      expect(completed.itemType).toBe(template.itemType)
      if (template.itemType === 'DRUG') {
        expect(VALID_ROUTES).toContain(completed.routeCode)
      } else {
        expect(completed.routeCode).toBe('')
      }
      expect(VALID_FREQUENCIES).toContain(completed.frequencyCode)
    }

    const customNames = [
      '测试口服片',
      '测试注射液',
      '测试雾化吸入液',
      '测试皮下注射用液',
      '测试静推液',
      '测试肌注液',
      '测试舌下片',
      '测试胶囊',
      '测试颗粒',
      '测试糖浆',
    ]
    for (const name of customNames) {
      const completed = completeOrderItem(name)
      expect(completed.source).toBe('heuristic')
      expect(completed.itemType).toBe('DRUG')
      expect(VALID_ROUTES).toContain(completed.routeCode)
      expect(VALID_FREQUENCIES).toContain(completed.frequencyCode)
      expect(completed.itemCode).toMatch(/^ORD-[A-Z0-9]+$/)
    }

    const view = readFileSync(resolve(__dirname, '../views/OrderManagementView.vue'), 'utf8')
    expect(view).toContain('suggestOrderItems')
    expect(view).toContain('completeOrderItem')
    expect(view).toContain('preventDefault')
    expect(view).toContain('Tab')
    expect(view).toContain('@keydown="onItemNameKeydown"')
    expect(view).toContain('@mousedown.prevent="applySuggestion(item)"')
    expect(view).toContain('onItemNameKeydown')
    expect(view).toContain('event.isComposing')
    expect(view).toContain('event.keyCode === 229')
    expect(view).toContain('role="combobox"')
    expect(view).toContain('aria-expanded')
    expect(view).toContain('aria-activedescendant')
    expect(view).toContain('scrollIntoView')
    expect(view).toContain('静脉滴注 IVGTT')
    expect(view).toContain('隔日一次（QOD）')
    expect(view).toContain('拆分预览')
    expect(view).toContain('正式开立并提交')
    expect(view).toContain('createFormal')
    // Phase 5：频次选项新增 Q4H/Q6H/Q8H/Q12H/QN
    expect(view).toContain('每8小时一次（Q8H）')
    expect(view).toContain('每12小时一次（Q12H）')
    expect(view).toContain('每晚一次（QN）')
    expect(view).not.toContain('立即一次 ST')
  })

  it('never rewrites continuous typing of similar drug names and only sync-completes full names or unique codes', () => {
    const targets = [
      { typed: '头孢曲松', expected: '注射用头孢曲松钠' },
      { typed: '甘精胰岛素', expected: '甘精胰岛素注射液' },
      { typed: '葡萄糖酸钙', expected: '葡萄糖酸钙注射液' },
    ]
    for (const { typed, expected } of targets) {
      for (let index = 1; index <= typed.length; index += 1) {
        const prefix = typed.slice(0, index)
        const decision = resolveItemNameChange(prefix)
        expect(decision.completion).toBeNull()
        expect(decision.clearItemCode).toBe(false)
      }
      const suggestion = suggestOrderItems(typed, 1)[0]
      expect(suggestion?.itemName).toBe(expected)
      const completion = completeOrderItem(typed)
      expect(completion.source).toBe('catalog')
      expect(completion.itemName).toBe(expected)
    }

    // 仅完整全名或唯一编码可同步自动补全；别名仅作为候选等待 Tab/Enter/点击确认
    expect(resolveItemNameChange('阿司匹林').completion).toBeNull()
    expect(resolveItemNameChange('二甲双胍').completion).toBeNull()
    expect(resolveItemNameChange('头孢').completion).toBeNull()
    expect(resolveItemNameChange('注射用头孢呋辛钠').completion?.itemName).toBe('注射用头孢呋辛钠')
    expect(resolveItemNameChange('注射用头孢呋辛钠').completion?.itemCode).toBe('XY-TB101')
    expect(resolveItemNameChange('xy-h115').completion?.itemName).toBe('盐酸奥司他韦胶囊')
    expect(resolveItemNameChange('   ')).toEqual({ completion: null, clearItemCode: true })
  })

  it('isolates IME composing keyboard events without preventDefault or applying completion', () => {
    const suggestions = suggestOrderItems('头孢', 8)
    for (const key of ['Tab', 'Enter', 'ArrowDown', 'ArrowUp', 'Escape']) {
      const preventDefault = vi.fn()
      const outcome = handleOrderItemKeydown(
        { key, isComposing: true, preventDefault },
        { itemName: '头孢曲松', suggestions, highlightedIndex: 0 },
      )
      expect(outcome.action).toBe('none')
      expect(outcome.completion).toBeNull()
      expect(outcome.closeSuggestions).toBe(false)
      expect(outcome.prevented).toBe(false)
      expect(preventDefault).not.toHaveBeenCalled()
    }

    const preventDefault = vi.fn()
    const keyCode229 = handleOrderItemKeydown(
      { key: 'Enter', keyCode: 229, preventDefault },
      { itemName: '阿司匹林', suggestions, highlightedIndex: 0 },
    )
    expect(keyCode229.action).toBe('none')
    expect(keyCode229.completion).toBeNull()
    expect(preventDefault).not.toHaveBeenCalled()
  })

  it('executes keyboard completion decisions for Tab, Enter, arrows and Escape', () => {
    let preventDefault = vi.fn()
    const blankTab = handleOrderItemKeydown(
      { key: 'Tab', preventDefault },
      { itemName: '   ', suggestions: [], highlightedIndex: 0 },
    )
    expect(blankTab.action).toBe('none')
    expect(blankTab.prevented).toBe(false)
    expect(preventDefault).not.toHaveBeenCalled()

    preventDefault = vi.fn()
    const tabAlias = handleOrderItemKeydown(
      { key: 'Tab', preventDefault },
      { itemName: '阿司匹林', suggestions: suggestOrderItems('阿司匹林', 8), highlightedIndex: 1 },
    )
    expect(tabAlias.action).toBe('complete')
    expect(tabAlias.completion?.itemName).toBe('阿司匹林肠溶片')
    expect(tabAlias.closeSuggestions).toBe(true)
    expect(preventDefault).toHaveBeenCalledTimes(1)

    const suggestions = suggestOrderItems('注射液', 8)
    preventDefault = vi.fn()
    const enter = handleOrderItemKeydown(
      { key: 'Enter', preventDefault },
      { itemName: '注射液', suggestions, highlightedIndex: 1 },
    )
    expect(enter.action).toBe('apply-suggestion')
    expect(enter.completion?.itemName).toBe(suggestions[1].itemName)
    expect(preventDefault).toHaveBeenCalledTimes(1)

    preventDefault = vi.fn()
    const down = handleOrderItemKeydown(
      { key: 'ArrowDown', preventDefault },
      { itemName: '注射液', suggestions, highlightedIndex: 0 },
    )
    expect(down.action).toBe('move-highlight')
    expect(down.highlightedIndex).toBe(1)
    expect(preventDefault).toHaveBeenCalledTimes(1)

    preventDefault = vi.fn()
    const up = handleOrderItemKeydown(
      { key: 'ArrowUp', preventDefault },
      { itemName: '注射液', suggestions, highlightedIndex: 0 },
    )
    expect(up.action).toBe('move-highlight')
    expect(up.highlightedIndex).toBe(suggestions.length - 1)
    expect(preventDefault).toHaveBeenCalledTimes(1)

    preventDefault = vi.fn()
    const escape = handleOrderItemKeydown(
      { key: 'Escape', preventDefault },
      { itemName: '注射液', suggestions, highlightedIndex: 0 },
    )
    expect(escape.action).toBe('close')
    expect(escape.closeSuggestions).toBe(true)
    expect(preventDefault).not.toHaveBeenCalled()
  })

  it('removes BED templates and never suggests or auto-completes bed items', () => {
    expect((ORDER_ITEM_TYPES as readonly string[])).not.toContain('BED')
    expect(ORDER_ITEM_CATALOG.some((item) => (item.itemType as string) === 'BED')).toBe(false)
    expect(ORDER_ITEM_CATALOG.some((item) => /床位/.test(item.itemName))).toBe(false)

    expect(suggestOrderItems('床位')).toEqual([])
    expect(suggestOrderItems('床位费')).toEqual([])
    expect(suggestOrderItems('普通床位费')).toEqual([])
    expect(suggestOrderItems('重症监护床位费')).toEqual([])

    for (const keyword of ['床位', '床位费', '普通床位费', '重症监护床位费']) {
      const completed = completeOrderItem(keyword)
      expect(completed.source).toBe('none')
      expect(completed.itemCode).toBe('')
      expect(completed.itemName).toBe('')
      expect(completed.routeCode).toBe('')
      expect(completed.frequencyCode).toBe('')
      expect(completed.unitPrice).toBe(0)
      expect(completed.durationDays).toBe(1)
      expect(completed.highRisk).toBe(false)
      expect(completed.skinTestRequired).toBe(false)
      expect(completed.itemType).not.toBe('BED')
    }
    expect(completeOrderItem('床位', 8, 'NURSING')).toMatchObject({
      source: 'none',
      itemCode: '',
      itemType: 'NURSING',
    })
  })
})
