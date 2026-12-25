import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

const viewsRoot = resolve(__dirname, '../views')

function styleBlocksOf(vueSource: string): string {
  const matches = [...vueSource.matchAll(/<style[^>]*>([\s\S]*?)<\/style>/g)]
  return matches.map((m) => m[1] ?? '').join('\n')
}

describe('UI-Wave 3 pages Quiet Clinic refinement contract', () => {
  it('clears all hardcoded hex colors and adds focus-visible & tabular-nums in BedBoardView styles', () => {
    const src = readFileSync(resolve(viewsRoot, 'BedBoardView.vue'), 'utf8')
    const css = styleBlocksOf(src)

    expect(css).not.toMatch(/#[0-9a-fA-F]{3,6}\b/)
    expect(css).toContain(':focus-visible')
    expect(css).toContain('tabular-nums')
    expect(css).toContain('@media')
  })

  it('upgrades ConfigManagementView styles with semantic tokens, responsive media query and zero hardcoded hex', () => {
    const src = readFileSync(resolve(viewsRoot, 'ConfigManagementView.vue'), 'utf8')
    const css = styleBlocksOf(src)

    expect(css).not.toMatch(/#[0-9a-fA-F]{3,6}\b/)
    expect(css).toContain('@media')
    expect(css).toContain('var(--radius-lg)')
  })

  it('upgrades ProfileView to Quiet Clinic section cards, removes AI indigo #4f46e5, adds tabular-nums and responsive layout', () => {
    const src = readFileSync(resolve(viewsRoot, 'ProfileView.vue'), 'utf8')
    const css = styleBlocksOf(src)

    expect(src).toContain('section-card')
    expect(src).toContain('formatDurationSeconds')
    expect(css).not.toContain('#4f46e5')
    expect(css).not.toMatch(/#[0-9a-fA-F]{3,6}\b/)
    expect(css).toContain('tabular-nums')
    expect(css).toContain('@media')
  })
})
