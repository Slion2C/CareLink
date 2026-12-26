import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  bedAssignmentTypeLabel,
  examAdviceStatusLabel,
  labelOf,
  sanitizeDisplayText,
} from '../utils/labels'
import { formatEncounterStatus } from '../components/workbench/workbenchHelpers'
import { evidenceDegraded } from '../composables/useEmrEditor'

const SRC_ROOT = resolve(__dirname, '..')

describe('Batch 3：全局枚举中文映射、误译修正与反馈联动契约', () => {
  it('B-08：专用语境函数避免检查 AI 建议误译为待取药、床位分配误译为入院记录，且 12 类高频枚举全部映射中文', () => {
    expect(examAdviceStatusLabel('READY')).toBe('已就绪')
    expect(examAdviceStatusLabel('NONE')).toBe('暂无')
    expect(examAdviceStatusLabel('FAILED')).toBe('获取失败')

    expect(bedAssignmentTypeLabel('ADMISSION')).toBe('入院分床')
    expect(bedAssignmentTypeLabel('TRANSFER')).toBe('转床')
    expect(bedAssignmentTypeLabel('ADD_BED')).toBe('临时加床')

    const requiredMappings: Record<string, string> = {
      SAVED: '已保存',
      ATTENDING_REVIEW: '上级医师审签',
      ADD: '新增',
      REMOVE: '删除',
      UPDATE: '修改',
      DIRECTLY_SUPPORTED: '直接证据支持',
      DOCTOR_INPUT: '医生录入',
      AI_INFERENCE: 'AI 推理',
      CRITICAL_VALUE: '危急值处置',
      HIGH: '高危',
      CONTRAINDICATED: '禁忌',
      LOCAL_WITH_PAYMENT: '本地结算（含缴费单）',
      RELEASED: '已释放',
      ENDED: '已结束',
      CONSULTANT: '会诊医师',
      PROPOSED: '已生成建议',
      GENERATED: '已生成',
      EMERGENCY_NOTE: '急诊病历',
      SUBMITTING: '提交中',
      PENDING_UPLOAD: '待上传',
      MEDICATION: '给药',
      INJECTION: '注射',
      LAB_COLLECT: '检验采集',
      EXAM_TRANSPORT: '检查护送',
      NURSING_CARE: '护理操作',
    }
    for (const [code, expected] of Object.entries(requiredMappings)) {
      expect(labelOf(code), `labelOf(${code})`).toBe(expected)
    }

    expect(sanitizeDisplayText('病情等级:CRITICAL')).toContain('危重')
    expect(sanitizeDisplayText('病情等级:CRITICAL')).not.toContain('CRITICAL')
  })

  it('M-12 + M-14：formatEncounterStatus 支持 PENDING_DISCHARGE，evidenceDegraded 兼容 NOT_FOUND/CONFLICT/UNSUPPORTED', () => {
    expect(formatEncounterStatus('PENDING_DISCHARGE')).toEqual({ label: '待出院', tone: 'warning' })
    expect(evidenceDegraded([{ supportStatus: 'NOT_FOUND', ragDocVersion: '2026.1' }])).toBe(true)
    expect(evidenceDegraded([{ supportStatus: 'CONFLICT', ragDocVersion: '2026.1' }])).toBe(true)
    expect(evidenceDegraded([{ supportStatus: 'UNSUPPORTED', ragDocVersion: '2026.1' }])).toBe(true)
    expect(evidenceDegraded([{ supportStatus: 'DIRECTLY_SUPPORTED', ragDocVersion: '2026.1' }])).toBe(false)
  })

  it('B-07 + B-08 + M-12 + M-14：专用函数接入页面、清理多余引号与裸码、出院撤单同步状态、全仓 .vue ≤500', () => {
    const examPanel = readFileSync(resolve(SRC_ROOT, 'components/outpatient/OutpatientExamPanel.vue'), 'utf8')
    const copilot = readFileSync(resolve(SRC_ROOT, 'components/outpatient/OutpatientCopilotAside.vue'), 'utf8')
    const drawer = readFileSync(resolve(SRC_ROOT, 'components/workbench/WorkbenchHomeDetailDrawer.vue'), 'utf8')
    const dialogs = readFileSync(resolve(SRC_ROOT, 'components/discharge/DischargeDialogs.vue'), 'utf8')
    const useDischargeSrc = readFileSync(resolve(SRC_ROOT, 'composables/useDischarge.ts'), 'utf8')

    expect(examPanel).toContain('examAdviceStatusLabel')
    expect(copilot).toContain('examAdviceStatusLabel')
    expect(drawer).toContain('bedAssignmentTypeLabel')
    expect(dialogs).not.toMatch(/<el-form-item label="付款人账号">\s*''/)
    expect(useDischargeSrc).toContain("status: 'IN_HOSPITAL'")
    expect(useDischargeSrc).toContain("status: 'PENDING_DISCHARGE'")

    for (const rel of [
      'components/outpatient/OutpatientExamPanel.vue',
      'components/outpatient/OutpatientCopilotAside.vue',
      'components/workbench/WorkbenchHomeDetailDrawer.vue',
      'components/discharge/DischargeDialogs.vue',
      'components/outpatient/OutpatientPrescriptionPanel.vue',
      'components/outpatient/OutpatientAllergyPanel.vue',
      'views/AdmissionListView.vue',
      'views/QualityControlView.vue',
    ]) {
      const content = readFileSync(resolve(SRC_ROOT, rel), 'utf8')
      expect(content.split(/\r?\n/).length, `${rel} <= 500`).toBeLessThanOrEqual(500)
    }
  })
})
