import { afterEach, describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import type { InternalAxiosRequestConfig } from 'axios'
import { http, resetApiClientForTests } from '../api/client'
import { useEmrFullViewer } from '../composables/useEmrFullViewer'

/**
 * AGY 按需懒加载「查看完整病历」与自动触发既往史前端红灯契约测试（严禁编码实现方删改断言）：
 * 1. useEmrFullViewer 初始化零请求，仅点击 openRecord(id) 时按需并发查询 F-02/F-05/F-08，尊重自定义 baseURL；
 * 2. 支持版本切换、reset/dispose 立即清空旧病历并丢弃迟到响应防切患者串页；
 * 3. OutpatientStationView 在确认患者到达后自动静默触发 extractPastHistory；
 * 4. OutpatientConsultationSection / ConsultationView / EmrFullRecordDrawer 具备“查看完整病历”与“未填写”，0 storageUri / 0 baseURL:''。
 */
function okEnvelope(config: InternalAxiosRequestConfig, data: unknown) {
  return {
    data: {
      code: 200,
      message: '成功',
      data,
      traceId: 'tr-emr-lazy-viewer',
      timestamp: '2026-12-22T06:36:00Z',
    },
    status: 200,
    statusText: 'OK',
    headers: {},
    config,
  }
}

describe('Lazy Full EMR Viewer & Auto Past-History Trigger Frontend Contract', () => {
  const srcRoot = resolve(__dirname, '..')
  const originalBaseURL = http.defaults.baseURL

  afterEach(() => {
    http.defaults.baseURL = originalBaseURL
    resetApiClientForTests()
    http.defaults.adapter = undefined
  })

  it('fetches F-02/F-05/F-08 strictly on openRecord click and drops stale responses on reset', async () => {
    http.defaults.baseURL = 'https://emr.carelink.test/api/inpatient/v1'
    const calls: Array<{ method: string; url: string }> = []
    const delayed: { release: (() => void) | null } = { release: null }

    http.defaults.adapter = async (config) => {
      const base = (config.baseURL ?? '').replace(/\/+$/, '')
      const path = config.url ?? ''
      const full = `${base}${path.startsWith('/') ? '' : '/'}${path}`
      calls.push({ method: (config.method ?? 'get').toUpperCase(), url: full })

      if (path === '/emr-records/8802') {
        await new Promise<void>((resolveDelay) => {
          delayed.release = resolveDelay
        })
      }
      if (path.endsWith('/versions')) {
        return okEnvelope(config, [
          {
            versionId: 'v1',
            recordId: '8801',
            versionNo: 1,
            sections: [
              { code: 'chiefComplaint', title: '主诉', content: '初版主诉' },
              { code: 'treatmentPlan', title: '处理计划', content: '完善血常规检查' },
            ],
            contentHash: 'abcdef1234567890',
            source: 'AI_GENERATED',
            changeReason: null,
            versionStatus: 'ACTIVE',
            aiGenerationId: 'g1',
            basedOnVersionId: null,
            createdBy: '90003',
            createdAt: '2026-12-22T06:30:00Z',
          },
          {
            versionId: 'v2',
            recordId: '8801',
            versionNo: 2,
            sections: [
              { code: 'chiefComplaint', title: '主诉', content: '修订主诉' },
              { code: 'treatmentPlan', title: '处理计划', content: '完善血常规检查，3日复诊' },
            ],
            contentHash: '9999991234567890',
            source: 'MANUAL',
            changeReason: '补充随访',
            versionStatus: 'ACTIVE',
            aiGenerationId: null,
            basedOnVersionId: 'v1',
            createdBy: '90003',
            createdAt: '2026-12-22T06:32:00Z',
          },
        ])
      }
      if (path.endsWith('/evidence')) {
        return okEnvelope(config, [
          {
            evidenceId: 'ev1',
            versionId: 'v1',
            sectionCode: 'treatmentPlan',
            fieldCode: null,
            sourceType: 'GUIDELINE',
            sourceId: 'DOC-1',
            sourceVersion: '2026.1',
            excerpt: '急性上呼吸道感染评估路径',
            confidence: 0.92,
            locator: null,
            ragDocVersion: '2026.1',
            supportStatus: 'SUPPORTED',
            reviewStatus: 'UNREVIEWED',
          },
        ])
      }
      return okEnvelope(config, {
        recordId: path.split('/').pop(),
        recordNo: 'EMR-8801',
        emrCategory: 'OUTPATIENT',
        encounterId: null,
        registrationId: '60001',
        patientId: '10001',
        recordType: 'OUTPATIENT_INITIAL',
        title: '门诊初诊病历',
        recordDate: '2026-12-22',
        recordSeq: 1,
        templateId: '10',
        templateVersion: '1.0',
        authorDoctorId: '3001',
        departmentId: '1001',
        status: 'DRAFT',
        reviewStage: 'NONE',
        dueRule: null,
        dueAt: null,
        qcStatus: null,
        qcReturnReason: null,
        qcRevisionNotice: false,
        currentVersionId: 'v2',
        creationSource: 'AI_GENERATED',
        signedAt: null,
        signedBy: null,
        archivedAt: null,
        version: 1,
        createdAt: '2026-12-22T06:30:00Z',
      })
    }

    // 1. 初始化零请求
    const viewer = useEmrFullViewer()
    expect(calls).toHaveLength(0)
    expect(viewer.open.value).toBe(false)

    // 2. 点击打开才按需并发查 F-02/F-05/F-08
    await viewer.openRecord('8801')
    expect(viewer.open.value).toBe(true)
    expect(calls.map((c) => `${c.method} ${c.url}`)).toEqual(
      expect.arrayContaining([
        'GET https://emr.carelink.test/api/inpatient/v1/emr-records/8801',
        'GET https://emr.carelink.test/api/inpatient/v1/emr-records/8801/versions',
        'GET https://emr.carelink.test/api/inpatient/v1/emr-records/8801/evidence',
      ]),
    )
    expect(viewer.record.value?.recordNo).toBe('EMR-8801')
    expect(viewer.selectedVersion.value?.versionNo).toBe(2)
    expect(viewer.evidences.value).toHaveLength(1)

    // 3. 切换历史版本不重发网络请求
    const callsBeforeSwitch = calls.length
    viewer.selectVersion(1)
    expect(viewer.selectedVersion.value?.versionNo).toBe(1)
    expect(calls.length).toBe(callsBeforeSwitch)

    // 4. 在途请求期间 reset 丢弃迟到响应
    const pending = viewer.openRecord('8802')
    viewer.reset()
    expect(viewer.open.value).toBe(false)
    expect(viewer.record.value).toBeNull()
    delayed.release?.()
    await pending
    expect(viewer.open.value).toBe(false)
    expect(viewer.record.value).toBeNull()

    viewer.dispose()
  })

  it('wires EmrFullRecordDrawer and auto past-history trigger with zero storageUri', () => {
    const station = readFileSync(resolve(srcRoot, 'views/OutpatientStationView.vue'), 'utf8')
    const section = readFileSync(
      resolve(srcRoot, 'components/outpatient/OutpatientConsultationSection.vue'),
      'utf8',
    )
    const view = readFileSync(resolve(srcRoot, 'views/ConsultationView.vue'), 'utf8')
    const drawer = readFileSync(resolve(srcRoot, 'components/emr/EmrFullRecordDrawer.vue'), 'utf8')

    expect(station).toContain('extractPastHistory')
    expect(station).toContain('silent: true')
    expect(section).toContain('EmrFullRecordDrawer')
    expect(section).toContain('查看完整病历')
    expect(view).toContain('EmrFullRecordDrawer')
    expect(view).toContain('查看完整病历')
    expect(drawer).toContain('未填写')

    for (const content of [station, section, view, drawer]) {
      expect(content).not.toContain('storageUri')
      expect(content).not.toContain('storage_uri')
      expect(content).not.toContain("baseURL: ''")
    }
  })
})
