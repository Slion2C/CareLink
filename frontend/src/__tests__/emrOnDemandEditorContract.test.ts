import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

/**
 * AGY 电子病历清理旧编辑区契约测试：
 * 移除左侧常驻「新建病历」表单与旧「病历列表」，仅保留患者盒子 + 可翻页书本；
 * 新建病历改为按钮弹窗（模板/标题/日期/门诊患者编号 + 创建），
 * 病历编辑器仅在 editor.store.current 存在（打开/创建病历）时按需显示。
 * 严禁编码实现方删改断言。
 */
describe('EMR Legacy Sidebar Cleanup Contract', () => {
  it('removes persistent legacy create/list sidebar and empty editor placeholder', () => {
    const view = readFileSync(resolve(__dirname, '../views/EmrWorkbenchView.vue'), 'utf8')

    expect(view).not.toContain('emr-side')
    expect(view).not.toContain('病历列表')
    expect(view).not.toContain('尚未打开病历')
    expect(view).not.toContain('<h3>新建病历</h3>')
    expect(view).not.toContain('暂无病历')
    // 不再存在旧的两栏 layout 侧栏结构
    expect(view).not.toContain('class="layout"')
  })

  it('creates new record from an on-demand dialog and shows editor only when a record is open', () => {
    const view = readFileSync(resolve(__dirname, '../views/EmrWorkbenchView.vue'), 'utf8')

    // 新建病历按钮触发弹窗
    expect(view).toContain('createDialogOpen')
    expect(view).toContain('@click="openCreateDialog"')
    expect(view).toContain('新建病历')
    expect(view).toMatch(/<el-dialog[^>]*v-model="createDialogOpen"/)
    expect(view).toContain('v-model="templateId"')
    expect(view).toContain('v-model="title"')
    expect(view).toContain('v-model="recordDate"')
    expect(view).toContain('v-model="patientId"')
    expect(view).toContain('@click="createRecord"')
    expect(view).toContain('editor.createRecord')

    // 编辑器按需显示：仅当 editor.store.current 存在时渲染
    expect(view).toContain('v-if="editor.store.current"')
    expect(view).toContain('editor.saveDraft()')
    expect(view).toContain('editor.sign(attestation)')
    expect(view).not.toMatch(/v-else[^>]*class="emr-main"/)
  })

  it('keeps book, patient boxes, outpatient load path and EMR permission/actions intact', () => {
    const view = readFileSync(resolve(__dirname, '../views/EmrWorkbenchView.vue'), 'utf8')

    expect(view).toContain('EmrRecordBook')
    expect(view).toContain('emr-patient-box')
    expect(view).toContain('buildEmrBookPages')
    expect(view).toContain('bookPageIndex')
    expect(view).toContain('const { canEditEmr, canUseAiAssistant } = useRolePermissions()')
    expect(view).toContain('v-if="canEditEmr"')
    expect(view).toContain('v-if="canUseAiAssistant"')
    expect(view).toContain('editor.loadRecords()')
    expect(view).toContain('timelineStation.loadPatients()')
    expect(view).toContain('editor.saveDraft()')
    expect(view).toContain('editor.sign(attestation)')
    expect(view).toContain('editor.confirmArchive()')
    expect(view).not.toContain('AI 调取历史病历填写')
    expect(view).not.toContain('storageUri')
    expect(view).not.toContain("baseURL: ''")
    expect(view.includes("from '@/api") || view.includes('from "@/api')).toBe(false)
  })
})
