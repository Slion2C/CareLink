import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { isSelfOnlyNursingScope } from '../composables/useNursing'
import { rolePermissions } from '../composables/useRolePermissions'

/**
 * AGY 护理任务与工作量本人范围契约测试：
 * 1) isSelfOnlyNursingScope 仅将普通 NURSE（可执行但不可派工）判定为本人范围；
 *    护士长（可派工）/质控/医生/管理员等仍为病区范围；
 * 2) 护理工作台对普通护士隐藏「责任护士 ID」筛选并显示「仅显示本人任务与工作量」，
 *    同时清空 nurseId 过滤；护士长/质控保留该筛选；既有图表/任务表/操作/权限保持；
 * 3) 后端 NursingQueryService 对 NURSE 强制按本人护士档案过滤任务与工作量（另由后端
 *    NursingOwnScopeContractTest 进行接口级验证），质控/护士长保持病区全量只读/管理视图。
 * 严禁编码实现方删改断言。
 */
describe('Nursing Own Scope Contract', () => {
  it('marks only ordinary NURSE as self-scoped while head nurse and QC keep ward-wide view', () => {
    expect(isSelfOnlyNursingScope(rolePermissions(['NURSE']))).toBe(true)
    expect(isSelfOnlyNursingScope(rolePermissions(['HEAD_NURSE']))).toBe(false)
    expect(isSelfOnlyNursingScope(rolePermissions(['QC_OFFICER']))).toBe(false)
    expect(isSelfOnlyNursingScope(rolePermissions(['RESIDENT']))).toBe(false)
    expect(isSelfOnlyNursingScope(rolePermissions(['ATTENDING']))).toBe(false)
    expect(isSelfOnlyNursingScope(rolePermissions(['ADMIN']))).toBe(false)
    expect(isSelfOnlyNursingScope(rolePermissions(['NURSE', 'HEAD_NURSE']))).toBe(false)
    expect(isSelfOnlyNursingScope({ canAssignNursingTasks: false, canExecuteNursingTasks: false })).toBe(false)
    expect(isSelfOnlyNursingScope({})).toBe(false)

    const nurse = rolePermissions(['NURSE'])
    expect(nurse.canAssignNursingTasks).toBe(false)
    expect(nurse.canExecuteNursingTasks).toBe(true)
    const headNurse = rolePermissions(['HEAD_NURSE'])
    expect(headNurse.canAssignNursingTasks).toBe(true)
    expect(headNurse.canExecuteNursingTasks).toBe(true)
    const qc = rolePermissions(['QC_OFFICER'])
    expect(qc.canAssignNursingTasks).toBe(false)
    expect(qc.canExecuteNursingTasks).toBe(false)
  })

  it('hides nurseId filter and clears it for NURSE, showing own-scope hint while keeping head nurse/QC filter', () => {
    const view = readFileSync(resolve(__dirname, '../views/NursingWorkbenchView.vue'), 'utf8')

    expect(view).toContain('isSelfOnlyNursingScope')
    expect(view).toContain('selfOnly')
    expect(view).toMatch(/v-if="!selfOnly"[\s\S]{0,400}责任护士 ID/)
    expect(view).toContain('仅显示本人任务与工作量')
    expect(view).toContain("nursing.filters.nurseId = ''")
    expect(view).toMatch(/watch\(\s*selfOnly[\s\S]{0,240}nursing\.filters\.nurseId|watch\(\s*selfOnly/)

    // 护士长/质控仍保留责任护士 ID 筛选输入（仅护士隐藏）
    expect(view).toContain('v-model="nursing.filters.nurseId"')
    expect(view).toContain('placeholder="责任护士 ID"')

    // 既有工作量图、工作量表、任务表、筛选与操作全部保留
    for (const token of [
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
    ]) {
      expect(view, `NursingWorkbenchView 缺少 ${token}`).toContain(token)
    }
  })

  it('keeps view-layer API isolation and existing nursing permission boundaries intact', () => {
    const view = readFileSync(resolve(__dirname, '../views/NursingWorkbenchView.vue'), 'utf8')
    expect(view).not.toMatch(/from ['"]@\/api/)
    expect(view).not.toMatch(/from ['"]axios['"]/)

    // 普通护士仍可执行开始/完成/跳过，但不可派工；质控只读；护士长可派工
    const nurse = rolePermissions(['NURSE'])
    const head = rolePermissions(['HEAD_NURSE'])
    const qc = rolePermissions(['QC_OFFICER'])
    expect(nurse.canAssignNursingTasks).toBe(false)
    expect(nurse.canExecuteNursingTasks).toBe(true)
    expect(head.canAssignNursingTasks).toBe(true)
    expect(head.canExecuteNursingTasks).toBe(true)
    expect(qc.canAssignNursingTasks).toBe(false)
    expect(qc.canExecuteNursingTasks).toBe(false)
  })
})
