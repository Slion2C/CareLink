import { readdirSync, readFileSync, statSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

const srcRoot = resolve(__dirname, '..')

const WAVE_B3_TARGETS = [
  'views/OutpatientStationView.vue',
  'components/outpatient/OutpatientQueueSidebar.vue',
  'views/HandoverSafetyView.vue',
  'components/AdvancedConfigPanels.vue',
  'components/outpatient/OutpatientConsultationSection.vue',
  'components/AppShell.vue',
]

function lineCount(absPath: string): number {
  return readFileSync(absPath, 'utf8').split(/\r?\n/).length
}

function collectVueFiles(dir: string): string[] {
  const results: string[] = []
  for (const entry of readdirSync(dir)) {
    const full = resolve(dir, entry)
    const st = statSync(full)
    if (st.isDirectory()) {
      results.push(...collectVueFiles(full))
    } else if (entry.endsWith('.vue')) {
      results.push(full)
    }
  }
  return results
}

describe('Stage B Wave B3: 6 outpatient/handover/config/shell .vue files must be <= 500 lines', () => {
  for (const relPath of WAVE_B3_TARGETS) {
    it(`${relPath} is <= 500 lines`, () => {
      const count = lineCount(resolve(srcRoot, relPath))
      expect(count, `${relPath} has ${count} lines (limit: 500)`).toBeLessThanOrEqual(500)
    })
  }

  it('all subcomponents under components/handover, components/shell, components/config are <= 500 lines', () => {
    const subdirs = ['components/handover', 'components/shell', 'components/config']
    for (const sub of subdirs) {
      const absDir = resolve(srcRoot, sub)
      let files: string[] = []
      try {
        files = collectVueFiles(absDir)
      } catch {
        continue
      }
      for (const file of files) {
        const count = lineCount(file)
        expect(count, `${file} has ${count} lines (limit: 500)`).toBeLessThanOrEqual(500)
      }
    }
  })
})
