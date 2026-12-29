import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import {
  formatOrderRouteLabel,
  resolveExecutionPlanDrawerHint,
  resolveExecutionPlanEmptyText,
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

    // 校对通过同事务物化计划，执行中为空是异常，不能以「无可拆解/无需执行」掩盖。
    const activeEmpty = resolveExecutionPlanDrawerHint('ACTIVE', 0, false)
    expect(activeEmpty).toContain('已校对生效')
    expect(activeEmpty).toContain('未查到执行计划')
    expect(activeEmpty).not.toContain('无需额外执行操作')
    expect(activeEmpty).not.toContain('校对通过后生成执行计划')

    // 待校对无计划属正常，但必须先明说当前状态，不能只剩「校对通过后…」让人误判已校对。
    const pending = resolveExecutionPlanDrawerHint('PENDING_VERIFY', 0, false)
    expect(pending).toContain('待护士校对')
    expect(pending).toContain('尚未生成执行计划')
    expect(pending).toContain('校对通过')

    const draft = resolveExecutionPlanDrawerHint('DRAFT', 0, false)
    expect(draft).toContain('草稿')
    expect(draft).toContain('尚未提交校对')

    const returned = resolveExecutionPlanDrawerHint('RETURNED', 0, false)
    expect(returned).toContain('已被护士驳回')
    expect(returned).toContain('尚未生成执行计划')

    const stopped = resolveExecutionPlanDrawerHint('STOPPED', 1, false)
    expect(stopped).toContain('已停')
  })

  it('resolveExecutionPlanEmptyText 按状态说明空因为何，不统一显示「暂无数据」', () => {
    expect(resolveExecutionPlanEmptyText('PENDING_VERIFY')).toBe('待护士校对，尚未生成执行计划')
    expect(resolveExecutionPlanEmptyText('DRAFT')).toContain('草稿')
    expect(resolveExecutionPlanEmptyText('RETURNED')).toContain('驳回')
    expect(resolveExecutionPlanEmptyText('ACTIVE')).toContain('未查到执行计划')
    expect(resolveExecutionPlanEmptyText('STOPPED')).toContain('历史执行计划')
    for (const status of ['PENDING_VERIFY', 'DRAFT', 'RETURNED', 'ACTIVE', 'STOPPED', null]) {
      expect(resolveExecutionPlanEmptyText(status)).not.toBe('暂无数据')
    }
  })

  it('OrderManagementOtherDialogs 使用动态提示并提供护士前往护理执行页入口', () => {
    const dialogs = readFileSync(resolve(ROOT, 'components/orders/OrderManagementOtherDialogs.vue'), 'utf8')
    expect(dialogs).toContain('planDrawerHint')
    // 空表必须绑状态化空态文案（待校对/草稿/执行中异常），不得回落 Element Plus 默认「暂无数据」。
    expect(dialogs).toContain(':empty-text="planDrawerEmptyText"')
    // 抽屉须标明当前医嘱内容与状态，避免与同页执行中/待校对条数混淆。
    expect(dialogs).toContain('orderContent(activeOrder)')
    expect(dialogs).toContain('STATUS_LABELS[activeOrder.status]')
    expect(dialogs).toContain('canGoNursing')
    expect(dialogs).toContain('goNursingWorkbench')
    expect(dialogs).toContain('前往护理执行')
    expect(dialogs).not.toContain('title="校对通过后生成执行计划"')
  })
})
