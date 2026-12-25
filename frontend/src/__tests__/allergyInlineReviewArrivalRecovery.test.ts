import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it, vi } from 'vitest'
import { allergySeverityLabel, allergyTypeLabel } from '../utils/labels'
import * as callApi from '../api/outpatientCall'
import type { OutpatientCallView } from '../api/outpatientCall'
import { useOutpatientCall } from '../composables/useOutpatientCall'

const srcRoot = resolve(__dirname, '..')

function callView(overrides: Partial<OutpatientCallView> = {}): OutpatientCallView {
  return {
    registrationId: '60001',
    patientId: '10001',
    doctorId: '3001',
    departmentId: '1001',
    visitDate: '2026-12-25',
    queueNo: 1,
    status: 'IN_PROGRESS',
    calledAt: '2026-12-25T04:05:00Z',
    calledBy: '3001',
    callCount: 1,
    skipReason: null,
    arrivedAt: null,
    ...overrides,
  }
}

describe('中4 过敏行内确认与低文案', () => {
  it('过敏类型/严重度中文化，不露出药品费与 MODERATE', () => {
    expect(allergyTypeLabel('DRUG')).toBe('药物过敏')
    expect(allergyTypeLabel('FOOD')).toBe('食物过敏')
    expect(allergySeverityLabel('MODERATE')).toBe('中度')
    expect(allergySeverityLabel('SEVERE')).toBe('重度')
  })

  it('行内确认直接调复核接口，复核表单不再手填明细 ID', () => {
    const panel = readFileSync(
      resolve(srcRoot, 'components/outpatient/OutpatientAllergyPanel.vue'),
      'utf8',
    )
    expect(panel).toContain("inlineReview(row, 'CONFIRMED')")
    expect(panel).toContain('await submitReview()')
    expect(panel).toContain('allergyTypeLabel(row.allergyType)')
    expect(panel).toContain('allergySeverityLabel(row.severity)')
    expect(panel).not.toContain('placeholder="过敏明细ID"')
    expect(panel).not.toContain('pickReview')
  })

  it('既往史区不露出内部工具名与调用编号', () => {
    for (const file of [
      'components/outpatient/OutpatientConsultationSection.vue',
      'views/ConsultationView.vue',
    ]) {
      const source = readFileSync(resolve(srcRoot, file), 'utf8')
      expect(source).not.toContain('get_emr_history')
      expect(source).not.toContain('调用编号')
      expect(source).toContain('已参考历史病历')
    }
  })
})

describe('中6 到诊确认跨会话', () => {
  it('confirmArrival 调服务端落库接口并回填 arrivedAt', async () => {
    const station = useOutpatientCall()
    station.activeVisitDate.value = '2026-12-25'
    const arrived = callView({ arrivedAt: '2026-12-25T04:10:00Z' })
    const spy = vi.spyOn(callApi, 'confirmArrivalOutpatient').mockResolvedValue(arrived)
    try {
      const result = await station.confirmArrival(callView())
      expect(spy).toHaveBeenCalledWith('60001', expect.any(String))
      expect(result).toBe('2026-12-25T04:10:00Z')
      expect(station.isCallArrived(arrived)).toBe(true)
      expect(station.arrivalTimeOf(arrived)).toBe('2026-12-25T04:10:00Z')
    } finally {
      spy.mockRestore()
      station.dispose()
    }
  })

  it('重登录 loadQueue 以服务端 arrivedAt 恢复已到诊', async () => {
    const station = useOutpatientCall()
    const currentCall = callView({ arrivedAt: '2026-12-25T04:10:00Z' })
    const spy = vi.spyOn(callApi, 'getOutpatientCallQueue').mockResolvedValue({
      doctorId: '3001',
      visitDate: '2026-12-25',
      currentCall,
      waiting: [],
      skipped: [],
    })
    try {
      await station.loadQueue('2026-12-25')
      expect(station.queue.value?.currentCall?.registrationId).toBe('60001')
      expect(station.isCallArrived(station.queue.value?.currentCall)).toBe(true)
      expect(station.arrivalTimeOf(station.queue.value?.currentCall))
        .toBe('2026-12-25T04:10:00Z')
    } finally {
      spy.mockRestore()
      station.dispose()
    }
  })
})
