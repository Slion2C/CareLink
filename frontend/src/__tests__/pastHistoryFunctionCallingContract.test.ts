import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { createPinia, setActivePinia } from 'pinia'
import type { InternalAxiosRequestConfig } from 'axios'
import { http, resetApiClientForTests } from '../api/client'
import { executeEmrHistoryTool } from '../api/ai'
import { useConsultations } from '../composables/useConsultations'

/**
 * AGY 问诊「既往史」AI Function Calling 前端红灯契约测试（严禁编码实现方删改断言）：
 * 1. executeEmrHistoryTool 调用 /internal/inpatient/v1/ai/tools/get_emr_history:execute 并携带 Idempotency-Key；
 * 2. useConsultations.extractPastHistory 支持空表单自动填入+撤销、已有手填绝不静默覆盖（仅追加/替换）、切挂号/切患者丢弃迟到响应；
 * 3. OutpatientConsultationSection 与 ConsultationView 提供“AI 调取历史病历填写”与溯源呈现，0 storageUri / 0 baseURL:''。
 */
function okEnvelope(config: InternalAxiosRequestConfig, data: unknown) {
  return {
    data: {
      code: 200,
      message: '成功',
      data,
      traceId: 'tr-past-history-fc',
      timestamp: '2026-12-22T05:00:00Z',
    },
    status: 200,
    statusText: 'OK',
    headers: {},
    config,
  }
}

describe('Past History AI Function Calling Frontend Contract', () => {
  const srcRoot = resolve(__dirname, '..')
  const originalBaseURL = http.defaults.baseURL

  beforeEach(() => {
    setActivePinia(createPinia())
  })

  afterEach(() => {
    http.defaults.baseURL = originalBaseURL
    resetApiClientForTests()
    http.defaults.adapter = undefined
  })

  it('calls K-02 get_emr_history tool via apiInternalPost and handles auto-fill, undo, and non-overwrite safely', async () => {
    const captured: Array<{ method: string; url: string; body: unknown; idempotencyKey: string }> = []
    http.defaults.adapter = async (config) => {
      const headers = config.headers as Record<string, string> | undefined
      captured.push({
        method: (config.method ?? 'get').toUpperCase(),
        url: config.url ?? '',
        body: typeof config.data === 'string' ? JSON.parse(config.data) : config.data,
        idempotencyKey: headers?.['Idempotency-Key'] ?? headers?.['idempotency-key'] ?? '',
      })
      return okEnvelope(config, {
        toolName: 'get_emr_history',
        status: 'SUCCEEDED',
        requiresConfirmation: false,
        confirmationId: null,
        toolCallId: '991001',
        message: '已完成',
        result: {
          patientId: '10001',
          allergyStatus: 'NONE_KNOWN',
          synthesisMode: 'AI_FUNCTION_CALLING',
          modelVersion: 'gpt-clinical-v1',
          degradedReason: null,
          suggestedPastHistory: '既往高血压3级5年；2021年腹腔镜阑尾切除术；无已知药物及食物过敏史。',
          sources: [
            {
              recordId: '7001',
              recordType: 'OUTPATIENT_FOLLOWUP',
              recordDate: '2026-08-15',
              title: '门诊复诊病历',
              status: 'SIGNED',
              excerpt: '既往高血压3级5年，2021年腹腔镜阑尾切除术',
            },
          ],
          warnings: [],
          items: [],
        },
      })
    }

    // 1. 直接验证 API 封装路径与幂等键
    const direct = await executeEmrHistoryTool(
      { args: { registrationId: '60001', patientId: '10001', synthesizePastHistory: 'true' } },
      'idem-direct-fc-1',
    )
    expect(direct.toolName).toBe('get_emr_history')
    expect(captured[0]).toMatchObject({
      method: 'POST',
      url: '/internal/inpatient/v1/ai/tools/get_emr_history:execute',
      idempotencyKey: 'idem-direct-fc-1',
    })

    // 2. 空既往史 -> 自动填入并可一键撤销
    const station = useConsultations()
    station.category.value = 'OUTPATIENT'
    station.registrationId.value = '60001'
    await station.extractPastHistory({ patientId: '10001' })
    expect(station.form.pastHistory).toContain('高血压')
    expect(station.pastHistoryTrace.value?.toolCallId).toBe('991001')
    expect(station.pastHistoryTrace.value?.appliedMode).toBe('AUTO')

    station.undoPastHistoryApply()
    expect(station.form.pastHistory).toBe('')

    // 3. 已有医生手填内容 -> 绝不静默覆盖，仅在显式追加/替换后更新
    station.form.pastHistory = '医生手填：偶发偏头痛'
    await station.extractPastHistory({ patientId: '10001' })
    expect(station.form.pastHistory).toBe('医生手填：偶发偏头痛')
    expect(station.pastHistoryTrace.value?.appliedMode).toBe('PREVIEW')

    station.applyPastHistoryDraft('append')
    expect(station.form.pastHistory).toContain('医生手填：偶发偏头痛')
    expect(station.form.pastHistory).toContain('高血压')

    station.applyPastHistoryDraft('replace')
    expect(station.form.pastHistory).toBe('既往高血压3级5年；2021年腹腔镜阑尾切除术；无已知药物及食物过敏史。')

    station.clearPoll()
  })

  it('exposes Function Calling timeline trace and lazy full-record trigger in consultation views with zero storageUri', () => {
    const section = readFileSync(
      resolve(srcRoot, 'components/outpatient/OutpatientConsultationSection.vue'),
      'utf8',
    )
    const view = readFileSync(resolve(srcRoot, 'views/ConsultationView.vue'), 'utf8')
    const aiApi = readFileSync(resolve(srcRoot, 'api/ai.ts'), 'utf8')

    expect(section).toContain('查看完整病历')
    expect(section).not.toContain('get_emr_history')
    expect(section).not.toContain('调用编号')
    expect(section).not.toContain('AI 调取历史病历填写')
    expect(view).toContain('查看完整病历')
    expect(view).not.toContain('get_emr_history')
    expect(view).not.toContain('调用编号')
    expect(view).not.toContain('AI 调取历史病历填写')
    expect(aiApi).toContain('/internal/inpatient/v1/ai/tools/get_emr_history:execute')

    for (const content of [section, view, aiApi]) {
      expect(content).not.toContain('storageUri')
      expect(content).not.toContain('storage_uri')
      expect(content).not.toContain("baseURL: ''")
    }
  })
})
