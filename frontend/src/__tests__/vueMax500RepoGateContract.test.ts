import { readdirSync, readFileSync, statSync } from 'node:fs'
import { relative, resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

const srcRoot = resolve(__dirname, '..')

function collectByExt(dir: string, suffix: string): string[] {
  const results: string[] = []
  for (const entry of readdirSync(dir)) {
    const full = resolve(dir, entry)
    const st = statSync(full)
    if (st.isDirectory()) {
      results.push(...collectByExt(full, suffix))
    } else if (entry.endsWith(suffix)) {
      results.push(full)
    }
  }
  return results
}

function lineCount(absPath: string): number {
  return readFileSync(absPath, 'utf8').split(/\r?\n/).length
}

describe('Stage B Final Repo Gate: every .vue file in frontend/src must be <= 500 lines', () => {
  it('enforces <= 500 lines across 100% of .vue components and views', () => {
    const allVue = collectByExt(srcRoot, '.vue')
    expect(allVue.length).toBeGreaterThanOrEqual(38)

    const violations = allVue
      .map((abs) => ({
        file: relative(srcRoot, abs).replace(/\\/g, '/'),
        lines: lineCount(abs),
      }))
      .filter((item) => item.lines > 500)
      .sort((a, b) => b.lines - a.lines)

    expect(
      violations,
      `Found ${violations.length} .vue files exceeding 500 lines: ${JSON.stringify(violations)}`,
    ).toEqual([])
  })

  it('enforces clean companion .styles.scss files (no <style> tags, no literal :deep(), no hardcoded #hex)', () => {
    const scssFiles = collectByExt(srcRoot, '.styles.scss')
    expect(scssFiles.length).toBeGreaterThan(0)
    for (const abs of scssFiles) {
      const rel = relative(srcRoot, abs).replace(/\\/g, '/')
      const content = readFileSync(abs, 'utf8')
      expect(content, `${rel} must not contain <style`).not.toMatch(/<style/i)
      expect(content, `${rel} must not contain literal :deep(`).not.toContain(':deep(')
      expect(content, `${rel} must not contain hardcoded #hex`).not.toMatch(/#[0-9a-fA-F]{3,6}\b/)
    }
  })
})
