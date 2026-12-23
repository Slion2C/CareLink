import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import type { NurseWorkload } from '../api/nursing'
import { nursingShiftLabel, workloadChartOption } from '../composables/useNursing'

/**
 * AGY 护理工作量图表契约测试：
 * 每个「护士 + 班次」为一组，已完成/待执行/已跳过必须是各自独立的柱子（分组柱状图，不堆叠），
 * 且限制柱宽避免单组/单护士时柱子拉满整行；工作量点数保留折线；班次显示中文；
 * 多护士/多班次按组并排展示，空数据安全返回空轴与空数据。
 * 严禁编码实现方删改断言。
 */

function rowOf(overrides: Partial<NurseWorkload> = {}): NurseWorkload {
  return {
    wardId: 'W01',
    nurseId: '4011',
    nurseName: '护士',
    statDate: '2026-12-23',
    shiftCode: 'DAY',
    taskTotal: 6,
    taskCompleted: 1,
    taskSkipped: 1,
    taskPending: 4,
    workloadPoints: 1.5,
    generatedAt: '2026-12-23T02:00:00Z',
    ...overrides,
  }
}

describe('Nursing Workload Chart Contract', () => {
  it('renders grouped non-stacked bars with bounded width instead of one full-width stacked column', () => {
    const single = workloadChartOption([rowOf()])
    expect(single.xAxis.data).toEqual(['护士 · 白班'])

    const series = single.series as Array<Record<string, unknown>>
    expect(series[0]).toMatchObject({ name: '已完成', type: 'bar', data: [1] })
    expect(series[1]).toMatchObject({ name: '待执行', type: 'bar', data: [4] })
    expect(series[2]).toMatchObject({ name: '已跳过', type: 'bar', data: [1] })
    for (const bar of series.slice(0, 3)) {
      expect(bar.type).toBe('bar')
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

    const multi = workloadChartOption([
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
    ])
    expect(multi.xAxis.data).toEqual(['护士 · 白班', '住院护士 · 小夜班'])
    const multiSeries = multi.series as Array<Record<string, unknown>>
    expect(multiSeries[0].data).toEqual([1, 0])
    expect(multiSeries[1].data).toEqual([4, 2])
    expect(multiSeries[2].data).toEqual([1, 0])
    expect(multiSeries[3].data).toEqual([1.5, 0.8])

    // 空数据安全
    const empty = workloadChartOption([])
    expect(empty.xAxis.data).toEqual([])
    const emptySeries = empty.series as Array<Record<string, unknown>>
    expect(emptySeries[0].data).toEqual([])
    expect(emptySeries[1].data).toEqual([])
  })

  it('formats shift labels in Chinese and keeps readable fallback for unnamed nurse or unknown shift', () => {
    expect(nursingShiftLabel('DAY')).toBe('白班')
    expect(nursingShiftLabel('EVENING')).toBe('小夜班')
    expect(nursingShiftLabel('NIGHT')).toBe('大夜班')
    expect(nursingShiftLabel('')).toBe('未分班')
    expect(nursingShiftLabel(null)).toBe('未分班')
    expect(nursingShiftLabel('CUSTOM')).toBe('CUSTOM')

    const unnamed = workloadChartOption([
      rowOf({ nurseId: '4011', nurseName: null, shiftCode: 'NIGHT' }),
    ])
    expect(unnamed.xAxis.data).toEqual(['4011 · 大夜班'])
  })

  it('keeps chart component wired to the shared option builder and removes stacked task series', () => {
    const source = readFileSync(resolve(__dirname, '../composables/useNursing.ts'), 'utf8')
    expect(source).not.toContain("stack: 'tasks'")
    expect(source).toContain('barMaxWidth')
    expect(source).toContain('nursingShiftLabel')

    const chart = readFileSync(resolve(__dirname, '../components/NurseWorkloadChart.vue'), 'utf8')
    expect(chart).toContain('workloadChartOption(props.rows)')
    expect(chart).toContain('role="img"')
  })
})
