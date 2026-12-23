import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { isSelfOnlyNursingScope, nursingActionVisibility } from '../composables/useNursing'
import { rolePermissions } from '../composables/useRolePermissions'

function viewSource(): string {
  return readFileSync(resolve(__dirname, '../views/NursingWorkbenchView.vue'), 'utf8')
}

describe('Nursing own scope behavior', () => {
  it('marks only ordinary NURSE as self-scoped and keeps head nurse/QC/other roles ward-wide', () => {
    expect(isSelfOnlyNursingScope(rolePermissions(['NURSE']))).toBe(true)
    expect(isSelfOnlyNursingScope(rolePermissions(['HEAD_NURSE']))).toBe(false)
    expect(isSelfOnlyNursingScope(rolePermissions(['QC_OFFICER']))).toBe(false)
    expect(isSelfOnlyNursingScope(rolePermissions(['RESIDENT']))).toBe(false)
    expect(isSelfOnlyNursingScope(rolePermissions(['ATTENDING']))).toBe(false)
    expect(isSelfOnlyNursingScope(rolePermissions(['CHIEF']))).toBe(false)
    expect(isSelfOnlyNursingScope(rolePermissions(['DOCTOR']))).toBe(false)
    expect(isSelfOnlyNursingScope(rolePermissions(['ADMIN']))).toBe(false)
    expect(isSelfOnlyNursingScope(rolePermissions(['NURSE', 'HEAD_NURSE']))).toBe(false)
    expect(isSelfOnlyNursingScope({ canAssignNursingTasks: false, canExecuteNursingTasks: true })).toBe(true)
    expect(isSelfOnlyNursingScope({ canAssignNursingTasks: true, canExecuteNursingTasks: true })).toBe(false)
    expect(isSelfOnlyNursingScope({ canAssignNursingTasks: false, canExecuteNursingTasks: false })).toBe(false)
    expect(isSelfOnlyNursingScope({})).toBe(false)
    expect(isSelfOnlyNursingScope({ canAssignNursingTasks: true })).toBe(false)
  })

  it('hides nurseId filter for NURSE, clears stale filter immediately, and keeps head nurse/QC filter', () => {
    const view = viewSource()

    for (const token of [
      'isSelfOnlyNursingScope',
      'const selfOnly = computed',
      'canAssignNursingTasks: canAssignNursingTasks.value',
      'canExecuteNursingTasks: canExecuteNursingTasks.value',
      'watch(selfOnly',
      'nursing.filters.nurseId = \'\'',
      '{ immediate: true }',
      '仅显示本人任务与工作量',
      'v-model="nursing.filters.nurseId"',
      'placeholder="责任护士 ID"',
      'class="nursing__scope-hint"',
      'NurseWorkloadChart',
      'nursing.workloads.value',
      'nursing.tasks.value',
      'nursingActionVisibility',
      'openAssign',
      'start(task)',
      'openComplete',
      'openSkip',
      'confirmAssign',
      'confirmComplete',
      'confirmSkip',
      'nursing.reload()',
      'loadWards',
      'visibleWards',
      'nursing.selectedWardId.value',
      'nursing.filters.date',
      'nursing.filters.shiftCode',
      'nursing.filters.status',
      'applyFilter',
      'changeWard',
      'onMounted',
    ]) {
      expect(view).toContain(token)
    }
    expect(view).toContain('import { computed, onMounted, ref, watch } from \'vue\'')
    expect(view).toMatch(/import \{[^}]*isSelfOnlyNursingScope[^}]*\} from '@\/composables\/useNursing'/)
    expect(view).toMatch(/v-if="!selfOnly"[\s\S]{0,400}责任护士 ID/)
    expect(view).toMatch(/watch\(\s*selfOnly[\s\S]{0,240}nursing\.filters\.nurseId/)
    expect(view).toContain('.nursing__scope-hint')
    expect(view).toContain('color: var(--muted)')
    expect(view).toContain('font-size: 12px')
  })

  it('keeps permission boundaries, action visibility and view API isolation intact', () => {
    const view = viewSource()
    const nurse = rolePermissions(['NURSE'])
    const head = rolePermissions(['HEAD_NURSE'])
    const qc = rolePermissions(['QC_OFFICER'])

    expect(nurse.canAssignNursingTasks).toBe(false)
    expect(nurse.canExecuteNursingTasks).toBe(true)
    expect(head.canAssignNursingTasks).toBe(true)
    expect(head.canExecuteNursingTasks).toBe(true)
    expect(qc.canAssignNursingTasks).toBe(false)
    expect(qc.canExecuteNursingTasks).toBe(false)

    expect(nursingActionVisibility(nurse, 'ASSIGNED')).toMatchObject({
      canAssign: false,
      canStart: true,
      canComplete: true,
      canSkip: true,
    })
    expect(nursingActionVisibility(head, 'PENDING')).toMatchObject({
      canAssign: true,
      canStart: true,
      canComplete: true,
      canSkip: true,
    })
    expect(nursingActionVisibility(qc, 'ASSIGNED')).toMatchObject({
      canAssign: false,
      canStart: false,
      canComplete: false,
      canSkip: false,
    })

    expect(view).toContain('nursingActionVisibility(')
    expect(view).toContain('actions(task).canAssign')
    expect(view).toContain('actions(task).canStart')
    expect(view).toContain('actions(task).canComplete')
    expect(view).toContain('actions(task).canSkip')
    expect(view).toContain('assignOpen')
    expect(view).toContain('completeOpen')
    expect(view).toContain('skipOpen')
    expect(view).toContain('<NurseWorkloadChart :rows="nursing.workloads.value" />')
    expect(view).toContain(':data="nursing.workloads.value"')
    expect(view).toContain(':data="nursing.tasks.value"')

    expect(view).not.toMatch(/from ['"]@\/api/)
    expect(view).not.toMatch(/from ['"]axios['"]/)
  })
})
