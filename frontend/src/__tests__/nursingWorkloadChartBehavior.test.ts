import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import type { NurseWorkload } from '../api/nursing'
import { nursingShiftLabel, workloadChartOption } from '../composables/useNursing'

function rowOf(overrides: Partial<NurseWorkload> = {}): NurseWorkload {
  return {
    wardId: 'W01',
    nurseId: '4011',
    nurseName: '护士',
    statDate: '2026-12-23',
    shiftCode: 'DAY',
    taskTotal: 6,
    taskCompleted: 1,
    taskPending: 4,
    taskSkipped: 1,
    workloadPoints: 1.5,
    generatedAt: '2026-12-23T02:00:00Z',
    ...overrides,
  }
}

describe('Nursing Workload Chart Behavior', () => {
  it('renders independent grouped bars for a single nurse with bounded width', () => {
    const option = workloadChartOption([rowOf()])
    expect(option.xAxis.data).toEqual(['护士 · 白班'])
    const series = option.series as Array<Record<string, unknown>>
    expect(series[0]).toMatchObject({ name: '已完成', type: 'bar', data: [1] })
    expect(series[1]).toMatchObject({ name: '待执行', type: 'bar', data: [4] })
    expect(series[2]).toMatchObject({ name: '已跳过', type: 'bar', data: [1] })
    for (const bar of series.slice(0, 3)) {
      expect(bar.stack).toBeUndefined()
      expect(Number(bar.barMaxWidth)).toBeGreaterThan(0)
      expect(Number(bar.barMaxWidth)).toBeLessThanOrEqual(40)
    }
    expect(series[3]).toMatchObject({
      name: '工作量点数',
      type: 'line',
      yAxisIndex: 1,
      data: [1.5],
    })
  })

  it('aligns multi-nurse labels, series data and shift label mapping', () => {
    const option = workloadChartOption([
      rowOf(),
      rowOf({
        nurseId: '4012',
        nurseName: '住院护士',
        shiftCode: 'EVENING',
        taskCompleted: 0,
        taskPending: 2,
        taskSkipped: 0,
        workloadPoints: 0.8,
      }),
      rowOf({
        nurseId: '4011',
        nurseName: null,
        shiftCode: 'NIGHT',
        taskCompleted: 3,
        taskPending: 1,
        taskSkipped: 0,
        workloadPoints: 2.5,
      }),
    ])
    expect(option.xAxis.data).toEqual(['护士 · 白班', '住院护士 · 小夜班', '4011 · 大夜班'])
    const series = option.series as Array<Record<string, unknown>>
    expect(series[0].data).toEqual([1, 0, 3])
    expect(series[1].data).toEqual([4, 2, 1])
    expect(series[2].data).toEqual([1, 0, 0])
    expect(series[3].data).toEqual([1.5, 0.8, 2.5])

    expect(nursingShiftLabel('DAY')).toBe('白班')
    expect(nursingShiftLabel('EVENING')).toBe('小夜班')
    expect(nursingShiftLabel('NIGHT')).toBe('大夜班')
    expect(nursingShiftLabel('')).toBe('未分班')
    expect(nursingShiftLabel(null)).toBe('未分班')
    expect(nursingShiftLabel(undefined)).toBe('未分班')
    expect(nursingShiftLabel('CUSTOM')).toBe('CUSTOM')
  })

  it('handles empty data safely and keeps component wiring unstacked', () => {
    const empty = workloadChartOption([])
    expect(empty.xAxis.data).toEqual([])
    const series = empty.series as Array<Record<string, unknown>>
    for (const item of series) {
      expect(item.data).toEqual([])
    }
    for (const bar of series.slice(0, 3)) {
      expect(bar.stack).toBeUndefined()
    }

    const source = readFileSync(resolve(__dirname, '../composables/useNursing.ts'), 'utf8')
    expect(source).not.toContain("stack: 'tasks'")
    const chart = readFileSync(resolve(__dirname, '../components/NurseWorkloadChart.vue'), 'utf8')
    expect(chart).toContain('workloadChartOption(props.rows)')
    expect(chart).toContain('role="img"')
  })
})
