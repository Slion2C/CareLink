import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import { isDuplicateAdmissionMessage } from '@/utils/admissionFlow'

const read = (path: string) => readFileSync(resolve(process.cwd(), path), 'utf8')

describe('重复住院拦截前端提示（高危1）', () => {
  it('识别后端重复住院提示（含住院号与病区/床位）', () => {
    expect(isDuplicateAdmissionMessage(
      '患者已在院（住院号 IP20261226001，心内一病区 / 12床），不能重复收住院',
    )).toBe(true)
    expect(isDuplicateAdmissionMessage(
      '患者已有未出院住院记录（预住院，住院号 IP1，病区待分配 / 床位待分配），不能重复收住院',
    )).toBe(true)
    expect(isDuplicateAdmissionMessage('床位不可用')).toBe(false)
    expect(isDuplicateAdmissionMessage('')).toBe(false)
    expect(isDuplicateAdmissionMessage(null)).toBe(false)
    expect(isDuplicateAdmissionMessage(undefined)).toBe(false)
  })

  it('入院申请页新建/提交/接收以弹窗展示重复住院提示，接收弹窗禁用确认', () => {
    const view = read('src/views/AdmissionListView.vue')
    expect(view).toContain('isDuplicateAdmissionMessage')
    expect(view).toContain("ElMessageBox.alert(message, '不能重复收住院'")
    expect(view).toContain("showAdmissionError('保存失败')")
    expect(view).toContain("showAdmissionError('提交失败')")
    expect(view).toContain("showAdmissionError('接收失败')")
    expect(view).toContain('duplicateAdmissionError')
    expect(view).toContain('Boolean(duplicateAdmissionError)')
  })

  it('门诊收住院以弹窗展示重复住院提示', () => {
    const view = read('src/views/OutpatientStationView.vue')
    expect(view).toContain('isDuplicateAdmissionMessage(message)')
    expect(view).toContain("ElMessageBox.alert(message, '不能重复收住院'")
  })
})
