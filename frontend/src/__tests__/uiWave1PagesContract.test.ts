import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

const viewsRoot = resolve(__dirname, '../views')

function styleBlocksOf(vueSource: string): string {
  const matches = [...vueSource.matchAll(/<style[^>]*>([\s\S]*?)<\/style>/g)]
  return matches.map((m) => m[1] ?? '').join('\n')
}

describe('UI-Wave 1 pages Quiet Clinic refinement contract', () => {
  it('upgrades AdmissionListView with section-card layout, responsive media query, focus-visible and zero hardcoded hex in styles', () => {
    const src = readFileSync(resolve(viewsRoot, 'AdmissionListView.vue'), 'utf8')
    const css = styleBlocksOf(src)

    expect(src).toContain('section-card')
    expect(css).toContain('@media')
    expect(css).toContain(':focus-visible')
    expect(css).not.toMatch(/#[0-9a-fA-F]{3,6}\b/)

    // 保留全部业务操作与权限
    for (const token of [
      'canCreateAdmission',
      'canAcceptAdmission',
      'canCancelAdmission',
      'openCreate',
      'openAccept',
      'confirmAccept',
      'refreshRecommendations',
      'createDraft',
      'submit(row)',
      'reject(row)',
      'cancel(row)',
    ]) {
      expect(src).toContain(token)
    }
  })

  it('upgrades NursingWorkbenchView with structured section cards, unified single style block, responsive media query and zero hardcoded hex in styles', () => {
    const src = readFileSync(resolve(viewsRoot, 'NursingWorkbenchView.vue'), 'utf8')
    const css = styleBlocksOf(src)

    expect(src).toContain('section-card')
    expect(css).toContain('@media')
    expect(css).toContain(':focus-visible')
    expect(css).not.toMatch(/#[0-9a-fA-F]{3,6}\b/)
    // 合并冗余双 style 块为单一 style scoped
    expect([...src.matchAll(/<style[^>]*>/g)].length).toBe(1)

    // 严守既有本人范围契约与全部操作
    for (const token of [
      'isSelfOnlyNursingScope',
      'placeholder="责任护士编号"',
      '仅显示本人任务与工作量',
      'class="nursing__scope-hint"',
      'NurseWorkloadChart',
      'CareAssessmentPanel',
      'openAssign',
      'openComplete',
      'openSkip',
    ]) {
      expect(src).toContain(token)
    }
  })

  it('upgrades HandoverSafetyView with semantic token banner, structured SBAR layout, responsive media query and zero hardcoded hex in styles', () => {
    const src = readFileSync(resolve(viewsRoot, 'HandoverSafetyView.vue'), 'utf8')
    const css = styleBlocksOf(src)

    expect(src).toContain('section-card')
    expect(css).toContain('@media')
    expect(css).not.toMatch(/#[0-9a-fA-F]{3,6}\b/)
    expect(css).not.toContain('#eef7f0')
    expect(css).not.toContain('#fdf0ef')
    expect(css).not.toContain('#b3261e')

    // 保留危急值签收、SBAR 交接班与过敏告警语义
    for (const token of [
      'canAckCriticalValue',
      'openAck',
      'confirmAck',
      'reloadAlerts',
      'reloadHandover',
      'extractAllergyWarnings',
      'isAllergyWarningText',
      'openEmrDraft',
    ]) {
      expect(src).toContain(token)
    }
  })
})
