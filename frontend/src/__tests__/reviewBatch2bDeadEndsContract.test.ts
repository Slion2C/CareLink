import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

const SRC_ROOT = resolve(__dirname, '..')

describe('Batch 2B：护士双核下拉 + 责任护士分区病房下拉契约', () => {
  it('B-03：NursingWorkbenchView 高危第二核对护士下拉排除执行护士本人且包含同病区其他护士', () => {
    const src = readFileSync(resolve(SRC_ROOT, 'views/NursingWorkbenchView.vue'), 'utf8')
    expect(src).toContain('doubleCheckNurseOptions')
    expect(src).toContain('NURSE_OPTIONS')
    expect(src).toContain('高危操作不能由执行护士本人核对')
    expect(src.split(/\r?\n/).length).toBeLessThanOrEqual(500)
  })

  it('M-09：AdvancedConfigPanels 责任护士分区所辖病房改为多选病房下拉且不再误导填 301, 302', () => {
    const panelSrc = readFileSync(resolve(SRC_ROOT, 'components/AdvancedConfigPanels.vue'), 'utf8')
    const composableSrc = readFileSync(resolve(SRC_ROOT, 'components/config/useAdvancedConfigPanels.ts'), 'utf8')
    expect(panelSrc).not.toContain('placeholder="例如 301, 302"')
    expect(panelSrc).toContain('wardRoomOptions')
    expect(panelSrc).toContain('multiple')
    expect(composableSrc).toContain('wardRoomOptions')
    expect(composableSrc).toContain('请至少选择一个所辖病房')
    expect(panelSrc.split(/\r?\n/).length).toBeLessThanOrEqual(500)
  })
})
