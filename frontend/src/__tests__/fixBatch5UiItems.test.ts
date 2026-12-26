import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import {
  addDaysToDateString,
  bedStatusLabel,
  fmtDateShanghai,
  labelOf,
  pathwayItemCategoryLabel,
  shiftLabel,
  todayInShanghai,
} from '../utils/labels'
import { sortOrders } from '../components/orders/orderQueue'
import { fetchAllCharges } from '../composables/useDischarge'
import {
  sessionOptionLabel,
  sessionOptionSubLabel,
  sessionTitle,
  sortSessionsByUpdatedDesc,
} from '../composables/usePersonalAssistant'
import type { Order } from '../api/orders'
import type { ChargeItem } from '../api/discharge'

function src(rel: string): string {
  return readFileSync(resolve(__dirname, '..', rel), 'utf8')
}

describe('第五批界面小项', () => {
  it('上海时区日期：凌晨 0–8 点不再默认昨天，入院日期不做 UTC 切片', () => {
    // 2026-12-25T16:30Z = 上海 2026-12-26 00:30
    expect(todayInShanghai(new Date('2026-12-25T16:30:00Z'))).toBe('2026-12-26')
    expect(fmtDateShanghai('2026-12-25T16:30:00Z')).toBe('2026-12-26')
    expect(fmtDateShanghai('2026-12-25T15:59:00Z')).toBe('2026-12-25')
    expect(addDaysToDateString('2026-12-26', -1)).toBe('2026-12-25')
    expect(addDaysToDateString('2027-01-01', -1)).toBe('2026-12-31')
    for (const rel of [
      'views/EmrWorkbenchView.vue',
      'views/ConsultationView.vue',
      'components/AiAssistantDrawer.vue',
      'components/outpatient/OutpatientConsultationSection.vue',
    ]) {
      expect(src(rel)).toContain('todayInShanghai()')
      expect(src(rel)).not.toContain('toISOString().slice(0, 10)')
    }
    expect(src('views/DischargeSettlementView.vue')).toContain('fmtDateShanghai(encounter.admissionTime)')
    expect(src('views/OrderManagementView.vue')).toContain('fmtDateShanghai(encounter.admissionTime)')
  })

  it('病历编辑区版本时间线格式化时间、类别中文', () => {
    const view = src('views/EmrWorkbenchView.vue')
    expect(view).toContain(':timestamp="fmtDateTime(item.createdAt)"')
    expect(view).toContain('emrCategoryLabel(editor.store.current.emrCategory)')
    expect(view).not.toContain('{{ editor.store.current.emrCategory }}')
  })

  it('门诊处方/检查/过敏三表均有发生时间列', () => {
    expect(src('components/outpatient/OutpatientPrescriptionPanel.vue'))
      .toContain('label="开立时间"')
    const exam = src('components/outpatient/OutpatientExamPanel.vue')
    expect(exam).toContain('label="申请时间"')
    expect(exam).toContain('fmtDateTime(row.createdAt)')
    const allergy = src('components/outpatient/OutpatientAllergyPanel.vue')
    expect(allergy.match(/label="记录时间"/g)).toHaveLength(3)
  })

  it('医嘱按开立时间排序（与卡片显示一致），缺失时回退生效时间', () => {
    const base = (orderId: string, createdAt: string, startTime: string): Order => ({
      orderId, encounterId: '1', orderType: 'LONG', status: 'ACTIVE',
      createdAt, startTime, items: [], executionPlans: [], version: 0,
    })
    // 生效时间更晚但开立更早者排后：排序依据是开立时间
    const sorted = sortOrders([
      base('1', '2026-12-25T01:00:00Z', '2026-12-26T01:00:00Z'),
      base('2', '2026-12-25T02:00:00Z', '2026-12-25T03:00:00Z'),
    ])
    expect(sorted.map((o) => o.orderId)).toEqual(['2', '1'])
    const view = src('views/OrderManagementView.vue')
    expect(view).toContain('开立 {{ row.createdAt')
    expect(view).toContain('生效 {{ row.startTime')
  })

  it('费用分页拉全：>200 条时最新费用不被截掉', async () => {
    const total = 450
    const fetchPage = async (page: number, size: number) => {
      const start = (page - 1) * size
      const items = Array.from(
        { length: Math.max(0, Math.min(size, total - start)) },
        (_, i) => ({ chargeId: String(total - start - i) }) as ChargeItem,
      )
      return { items, total }
    }
    const all = await fetchAllCharges('enc-1', fetchPage)
    expect(all).toHaveLength(total)
    expect(all[0].chargeId).toBe('450')
    expect(all[all.length - 1].chargeId).toBe('1')
  })

  it('助手历史会话按更新时间降序且下拉带日期，消息带时间戳', () => {
    const sessions = sortSessionsByUpdatedDesc([
      { sessionId: 'a', title: '旧会话', turnCount: 1, updatedAt: '2026-12-24T01:00:00Z' },
      { sessionId: 'b', title: '新会话', turnCount: 1, updatedAt: '2026-12-25T16:30:00Z' },
      { sessionId: 'c', title: '无时间', turnCount: 0, updatedAt: null },
    ])
    expect(sessions.map((s) => s.sessionId)).toEqual(['b', 'a', 'c'])
    // 主行只显示主题标题，日期+消息数在副行；编号式旧标题不展示
    expect(sessionOptionLabel(sessions[0])).toBe('新会话')
    expect(sessionOptionSubLabel(sessions[0])).toBe('2026-12-26 00:30 · 1 条消息')
    expect(sessionTitle({ sessionId: 'x', title: '3de70cda0a2045e2b8323aa21c267a19', turnCount: 1 })).toBe('新会话')
    expect(sessionTitle({ sessionId: 'x', title: '张心内·过敏史', turnCount: 2 })).toBe('张心内·过敏史')
    const panel = src('components/UnifiedAiAssistant.vue')
    expect(panel).toContain('sessionOptionLabel(item)')
    expect(panel).toContain('sessionOptionSubLabel(item)')
    expect(panel).toContain('fmtDateTime(turn.createdAt)')
  })

  it('床位状态与班次全站统一文案', () => {
    expect(bedStatusLabel('AVAILABLE')).toBe('空闲')
    expect(bedStatusLabel('RESERVED')).toBe('已预约')
    expect(bedStatusLabel('OCCUPIED')).toBe('已占用')
    expect(bedStatusLabel('CLEANING')).toBe('清洁中')
    expect(bedStatusLabel('MAINTENANCE')).toBe('维护中')
    expect(shiftLabel('DAY')).toBe('白班')
    expect(shiftLabel('EVENING')).toBe('小夜班')
    expect(shiftLabel('NIGHT')).toBe('大夜班')
    expect(labelOf('EVENING')).toBe('小夜班')
    expect(labelOf('NIGHT')).toBe('大夜班')
    for (const rel of [
      'views/BedBoardView.vue',
      'components/CanvasBedMap.vue',
      'views/NursingWorkbenchView.vue',
      'views/HandoverSafetyView.vue',
    ]) {
      const text = src(rel)
      expect(text).not.toContain('消毒中')
      expect(text).not.toContain('label="小夜"')
      expect(text).not.toContain('label="大夜"')
    }
  })

  it('高级配置下拉英文码中文化', () => {
    expect(labelOf('GUIDELINE')).toBe('临床指南')
    expect(labelOf('DRUG_KB')).toBe('药品知识库')
    expect(labelOf('QC_RULE')).toBe('质控规则')
    expect(labelOf('DEPRECATED')).toBe('已废弃')
    expect(pathwayItemCategoryLabel('DISCHARGE_CRITERIA')).toBe('出院标准')
    const panel = src('components/AdvancedConfigPanels.vue')
    expect(panel).not.toContain(':label="item"')
    expect(panel).not.toContain('prop="status"')
    expect(src('views/ConfigManagementView.vue')).not.toContain(':label="category"')
  })

  it('床号自然序：CAD 房号/床号与看板房间分组均走 naturalCompare', () => {
    expect(src('components/CanvasBedMap.vue')).toContain('naturalCompare(a.roomNo, b.roomNo)')
    expect(src('components/CanvasBedMap.vue')).toContain('naturalCompare(a.bedCode, b.bedCode)')
    expect(src('views/BedBoardView.vue')).toContain('naturalCompare(a[0], b[0])')
  })
})
