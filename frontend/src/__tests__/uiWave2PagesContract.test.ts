import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

const viewsRoot = resolve(__dirname, '../views')

function styleBlocksOf(vueSource: string): string {
  const matches = [...vueSource.matchAll(/<style[^>]*>([\s\S]*?)<\/style>/g)]
  return matches.map((m) => m[1] ?? '').join('\n')
}

describe('UI-Wave 2 pages Quiet Clinic style & accessibility contract', () => {
  it('clears all hardcoded hex colors and adds focus-visible & tabular-nums in OrderManagementView styles', () => {
    const src = readFileSync(resolve(viewsRoot, 'OrderManagementView.vue'), 'utf8')
    const css = styleBlocksOf(src)

    expect(css).not.toMatch(/#[0-9a-fA-F]{3,6}\b/)
    expect(css).toContain(':focus-visible')
    expect(css).toContain('tabular-nums')
    expect(css).toContain('@media')
  })

  it('upgrades EmrWorkbenchView styles with focus-visible, radius-lg cards and zero hardcoded hex', () => {
    const src = readFileSync(resolve(viewsRoot, 'EmrWorkbenchView.vue'), 'utf8')
    const css = styleBlocksOf(src)

    expect(css).not.toMatch(/#[0-9a-fA-F]{3,6}\b/)
    expect(css).toContain(':focus-visible')
    expect(css).toContain('var(--radius-lg)')
    expect(css).toContain('@media')
  })

  it('upgrades QualityControlView styles with focus-visible pills, tabular-nums KPIs, radius-lg cards and zero hex', () => {
    const src = readFileSync(resolve(viewsRoot, 'QualityControlView.vue'), 'utf8')
    const css = styleBlocksOf(src)

    expect(css).not.toMatch(/#[0-9a-fA-F]{3,6}\b/)
    expect(css).toContain(':focus-visible')
    expect(css).toContain('tabular-nums')
    expect(css).toContain('var(--radius-lg)')
    expect(css).toContain('@media')
  })

  it('clears all hardcoded hex colors (including #409eff) and adds focus-visible & tabular-nums in DischargeSettlementView styles', () => {
    const src = readFileSync(resolve(viewsRoot, 'DischargeSettlementView.vue'), 'utf8')
    const css = styleBlocksOf(src)

    expect(css).not.toMatch(/#[0-9a-fA-F]{3,6}\b/)
    expect(css).not.toContain('#409eff')
    expect(css).toContain(':focus-visible')
    expect(css).toContain('tabular-nums')
    expect(css).toContain('@media')
  })
})
