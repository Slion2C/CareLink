import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import {
  formatOrderRouteLabel,
  resolveExecutionPlanDrawerHint,
} from '../components/orders/useOrderManagement'

const ROOT = resolve(__dirname, '..')

describe('住院医嘱执行计划抽屉与给药途径契约', () => {
  it('formatOrderRouteLabel 正确识别 INHALE / INH 等途径，不展示未知途径', () => {
    expect(formatOrderRouteLabel('INHALE')).toContain('雾化吸入')
    expect(formatOrderRouteLabel('INH')).toContain('雾化吸入')
    expect(formatOrderRouteLabel('PO')).toContain('口服')
    expect(formatOrderRouteLabel('IVGTT')).toContain('静脉滴注')
    expect(formatOrderRouteLabel('inhale')).toContain('雾化吸入')
  })

  it('resolveExecutionPlanDrawerHint 对执行中介嘱不再误导提示「校对通过后生成执行计划」', () => {
    const activeWithPlans = resolveExecutionPlanDrawerHint('ACTIVE', 3, false)
    expect(activeWithPlans).toContain('护理执行')
    expect(activeWithPlans).not.toContain('校对通过后生成执行计划')

    const activeEmpty = resolveExecutionPlanDrawerHint('ACTIVE', 0, false)
    expect(activeEmpty).not.toContain('校对通过后生成执行计划')

    const pending = resolveExecutionPlanDrawerHint('PENDING_VERIFY', 0, false)
    expect(pending).toContain('校对通过')

    const stopped = resolveExecutionPlanDrawerHint('STOPPED', 1, false)
    expect(stopped).toContain('已停')
  })

  it('OrderManagementOtherDialogs 使用动态提示并提供护士前往护理执行页入口', () => {
    const dialogs = readFileSync(resolve(ROOT, 'components/orders/OrderManagementOtherDialogs.vue'), 'utf8')
    expect(dialogs).toContain('planDrawerHint')
    expect(dialogs).toContain('canGoNursing')
    expect(dialogs).toContain('goNursingWorkbench')
    expect(dialogs).toContain('前往护理执行')
    expect(dialogs).not.toContain('title="校对通过后生成执行计划"')
  })
})
