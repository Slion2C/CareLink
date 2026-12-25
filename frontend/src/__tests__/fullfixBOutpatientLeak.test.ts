import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import { labelOf, sanitizeDisplayText } from '../utils/labels'

function source(path: string): string {
  return readFileSync(resolve(__dirname, '..', path), 'utf8')
}

describe('问题组B：泄漏净化与门诊入口', () => {
  it('sanitizeDisplayText 去内部 ID 并中文化英文码（助手/SBAR 自由文本）', () => {
    const text = sanitizeDisplayText(
      '患者 encounterId=9001 病情 SERIOUS，危急值 UNACKED，签到状态 CHECKED_IN，阶段 FOO_BAR。',
    )
    expect(text).not.toContain('encounterId')
    expect(text).not.toContain('9001')
    expect(text).not.toContain('SERIOUS')
    expect(text).not.toContain('UNACKED')
    expect(text).not.toContain('CHECKED_IN')
    expect(text).not.toContain('FOO_BAR')
    expect(text).toContain('较重')
    expect(text).toContain('未签收')
    expect(text).toContain('已签到')
  })

  it('labelOf 覆盖检查/严重度/签到状态码', () => {
    expect(labelOf('SERIOUS')).toBe('较重')
    expect(labelOf('CHECK')).toBe('检查')
    expect(labelOf('INSPECTION')).toBe('检验')
    expect(labelOf('NOT_CHECKED_IN')).toBe('未签到')
    expect(labelOf('EXECUTING')).toBe('执行中')
    expect(labelOf('SOME_UNKNOWN_CODE')).toBe('未知状态')
  })

  it('检查面板有核验缴费入口且详情不裸露英文状态/分项 ID', () => {
    const panel = source('components/outpatient/OutpatientExamPanel.vue')
    expect(panel).toContain('核验缴费')
    expect(panel).toContain('@click="syncPayment"')
    expect(panel).toContain('canSyncPayment')
    expect(panel).not.toContain('prop="examState"')
    expect(panel).not.toContain('prop="checkInStatus"')
    expect(panel).not.toContain('prop="payStatus"')
    expect(panel).not.toContain('${view.checkInStatus}')
    expect(panel).not.toContain('SH-EXAM')
  })

  it('过号恢复入口：侧栏已过号区 + 工作站恢复按钮 + API 路径', () => {
    const sidebar = source('components/outpatient/OutpatientQueueSidebar.vue')
    expect(sidebar).toContain('已过号（恢复后排到队尾）')
    expect(sidebar).toContain('恢复候诊')
    expect(sidebar).toContain('restoreSkipped')
    const station = source('views/OutpatientStationView.vue')
    expect(station).toContain('恢复候诊（排队尾）')
    const api = source('api/outpatientCall.ts')
    expect(api).toContain('/restore-skipped')
    expect(api).toContain('skipped?')
  })

  it('助手渲染净化且患者列表不拼原始患者编号', () => {
    const assistant = source('components/UnifiedAiAssistant.vue')
    expect(assistant).toContain('sanitizeDisplayText(turn.text)')
    expect(assistant).not.toContain('${name}/${item.patientId}')
    expect(assistant).not.toContain('patientName || selectedPatient.patientId')
    const handover = source('views/HandoverSafetyView.vue')
    expect(handover).toContain('sanitizeDisplayText(item.situation)')
    expect(handover).toContain('sanitizeDisplayText(alert)')
  })
})
