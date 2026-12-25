import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it, vi } from 'vitest'
import { confirmIntent, type IntentAction } from '../api/ai'
import { http } from '../api/client'
import {
  batchDraftSummary,
  buildBatchConfirmOverrides,
  durationDaysFromText,
  frequencyCodeFromText,
  initialBatchDraftEdit,
  initialBatchDraftEdits,
} from '../components/orders/batchOrderDraft'
import { FREQUENCY_LABELS, fmtDateTime, frequencyLabel, labelOf } from '../utils/labels'

const view = readFileSync(resolve(__dirname, '../views/OrderManagementView.vue'), 'utf8')
const nursingView = readFileSync(resolve(__dirname, '../views/NursingWorkbenchView.vue'), 'utf8')

function action(overrides: Partial<IntentAction> = {}): IntentAction {
  return {
    actionId: 'act-1-CREATE_ORDER_DRAFT',
    type: 'CREATE_ORDER_DRAFT',
    label: '开立长期医嘱：头孢曲松钠',
    confidence: 0.86,
    requiresConfirmation: true,
    evidence: ['头孢曲松钠输液 Q8H 5天'],
    parameters: { itemName: '头孢曲松钠', segment: '头孢曲松钠输液 Q8H 5天' },
    ...overrides,
  }
}

describe('Phase 5 医嘱频次标签', () => {
  it('FREQUENCY_OPTIONS 含 Q4H/Q6H/Q8H/Q12H/QN 且与 FREQUENCY_LABELS 键一致', () => {
    const block = view.match(/const FREQUENCY_OPTIONS = \[([\s\S]*?)\] as const/)?.[1] ?? ''
    const values = [...block.matchAll(/value: '([A-Z0-9]+)'/g)].map((m) => m[1])
    expect(values).toEqual(expect.arrayContaining(['QD', 'BID', 'TID', 'QOD', 'Q4H', 'Q6H', 'Q8H', 'Q12H', 'QN']))
    expect([...values].sort()).toEqual(Object.keys(FREQUENCY_LABELS).sort())
    for (const label of ['每4小时一次（Q4H）', '每6小时一次（Q6H）', '每8小时一次（Q8H）', '每12小时一次（Q12H）', '每晚一次（QN）']) {
      expect(block).toContain(label)
      expect(Object.values(FREQUENCY_LABELS)).toContain(label)
    }
  })

  it('frequencyLabel/labelOf 中文显示新频次，未知码不裸露英文', () => {
    expect(frequencyLabel('Q8H')).toBe('每8小时一次（Q8H）')
    expect(frequencyLabel('QN')).toBe('每晚一次（QN）')
    expect(frequencyLabel('q4h')).toBe('每4小时一次（Q4H）')
    expect(frequencyLabel('ONCE')).toBe('仅一次')
    expect(frequencyLabel('')).toBe('—')
    expect(frequencyLabel(null)).toBe('—')
    expect(frequencyLabel('Q99H')).toBe('未知频次')
    expect(labelOf('Q12H')).toBe('每12小时一次（Q12H）')
    expect(labelOf('Q6H')).toBe('每6小时一次（Q6H）')
  })
})

describe('Phase 5 批量开医嘱草稿频次/疗程', () => {
  it('「输液 Q8H 5天」草稿初始化展示为每8小时一次、疗程 5 天', () => {
    const edit = initialBatchDraftEdit(action())
    expect(edit.frequencyCode).toBe('Q8H')
    expect(edit.durationDays).toBe(5)
    expect(batchDraftSummary(edit)).toContain('每8小时一次（Q8H） · 疗程 5 天')
  })

  it('parameters 优先于原文，中文频次/疗程可兜底解析', () => {
    expect(initialBatchDraftEdit(action({
      parameters: { frequencyCode: 'QN', durationDays: 7, segment: '阿托伐他汀每晚一次 30天' },
    }))).toMatchObject({ frequencyCode: 'QN', durationDays: 7 })
    expect(frequencyCodeFromText('胰岛素睡前注射')).toBe('QN')
    expect(frequencyCodeFromText('每6小时一次')).toBe('Q6H')
    expect(durationDaysFromText('疗程 14 天')).toBe(14)
    expect(durationDaysFromText('长期医嘱')).toBeNull()
  })

  it('确认 overrides 只带已勾选草稿的编辑后频次与疗程', () => {
    const first = action()
    const second = action({ actionId: 'act-2-CREATE_ORDER_DRAFT' })
    const query = action({ actionId: 'act-3-QUERY', type: 'QUERY' })
    const edits = initialBatchDraftEdits([first, second, query])
    expect(Object.keys(edits)).toEqual([first.actionId, second.actionId])
    edits[first.actionId] = { frequencyCode: 'Q6H', durationDays: 3, unitPrice: 4.5, unit: '瓶', priceMatched: true }
    const overrides = buildBatchConfirmOverrides(
      [first, second, query],
      [first.actionId, query.actionId],
      edits,
    )
    expect(overrides).toEqual({
      [first.actionId]: { frequencyCode: 'Q6H', durationDays: 3, unitPrice: 4.5, unit: '瓶' },
    })
  })

  it('confirmIntent 把 overrides 带入请求体，无 overrides 时保持 null', async () => {
    const envelope = {
      data: { code: 200, message: '成功', data: { intentId: 'i1' }, traceId: 't', timestamp: '2026-12-25T00:00:00Z' },
      status: 200, statusText: 'OK', headers: {}, config: {},
    }
    const post = vi.spyOn(http, 'post').mockResolvedValue(envelope as never)
    await confirmIntent('i1', ['act-1'], 'key-1', {
      'act-1': { frequencyCode: 'Q8H', durationDays: 5 },
    })
    expect(post).toHaveBeenCalledWith(
      '/ai/intents/i1/confirm',
      { selectedActionIds: ['act-1'], overrides: { 'act-1': { frequencyCode: 'Q8H', durationDays: 5 } } },
      expect.anything(),
    )
    await confirmIntent('i1', ['act-1'], 'key-2')
    expect(post).toHaveBeenLastCalledWith(
      '/ai/intents/i1/confirm',
      { selectedActionIds: ['act-1'], overrides: null },
      expect.anything(),
    )
    post.mockRestore()
  })

  it('草稿卡片可编辑频次与疗程，停嘱/跳过有费用退回提示', () => {
    expect(view).toContain('batchEdits[a.actionId].frequencyCode')
    expect(view).toContain('batchEdits[a.actionId].durationDays')
    expect(view).toContain('buildBatchConfirmOverrides')
    expect(view).toContain('未执行部分的已记账费用将自动退回')
    expect(nursingView).toContain('已记账的费用将自动退回')
    expect(nursingView).toContain('相关费用将自动退回')
  })
})


describe('Phase 5 修复：草稿带价 / 状态中文 / 上海时区', () => {
  it('生理盐水草稿目录回填单价，未匹配提示手动填', () => {
    const matched = initialBatchDraftEdit(action({
      parameters: { itemName: '生理盐水', segment: '生理盐水输液 Q8H 5天', unitPrice: 4.5, unit: '瓶', priceMatched: true },
    }))
    expect(matched.unitPrice).toBe(4.5)
    expect(matched.unit).toBe('瓶')
    expect(matched.priceMatched).toBe(true)
    expect(batchDraftSummary(matched)).toContain('单价 ¥4.50/瓶')

    const unmatched = initialBatchDraftEdit(action({
      parameters: { itemName: '不存在的项目xyz', segment: '不存在的项目xyz Q8H 5天', priceMatched: false },
    }))
    expect(unmatched.unitPrice).toBe(0)
    expect(unmatched.priceMatched).toBe(false)
    expect(batchDraftSummary(unmatched)).toContain('未匹配价格')
    expect(view).toContain('未匹配价格，请手动填写')
  })

  it('执行计划/任务状态全中文，不显示未知状态', () => {
    expect(labelOf('TASK_CREATED')).toBe('已生成任务')
    expect(labelOf('DELAYED')).toBe('已延迟')
    expect(labelOf('EXECUTED')).toBe('已执行')
    expect(labelOf('PARTIAL')).toBe('部分完成')
    expect(labelOf('PATIENT_REFUSED')).toBe('患者拒绝')
  })

  it('fmtDateTime 按 Asia/Shanghai 显示 UTC 时间', () => {
    expect(fmtDateTime('2026-12-24T22:00:00Z')).toBe('2026-12-25 06:00')
    expect(fmtDateTime('2026-12-24T14:00:00+08:00')).toBe('2026-12-24 14:00')
    expect(view).toContain('fmtDateTime(row.plannedTime)')
    expect(view).toContain('fmtDateTime(row.startTime)')
    expect(view).not.toContain("row.startTime?.replace('T'")
  })
})
