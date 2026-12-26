import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import { ApiError } from '../api/client'
import { toErrorMessage } from '../composables/clinicalAsync'
import { formatDischargeError } from '../composables/useDischarge'
import { InpatientErrorCode } from '../types/api'
import { humanizeErrorMessage, toUserErrorMessage } from '../utils/userErrorMessage'

const ROOT = resolve(__dirname, '..')

function readSrc(relPath: string): string {
  return readFileSync(resolve(ROOT, relPath), 'utf8')
}

describe('用户友好错误提示契约（零英文报错、零裸错误码）', () => {
  it('将纯英文网络/浏览器/HTTP/技术异常与裸错误码统一翻译为自然中文', () => {
    const cases: Array<[unknown, RegExp]> = [
      [new Error('Failed to fetch'), /网络/],
      [new Error('Network Error'), /网络/],
      [new Error('timeout of 15000ms exceeded'), /超时/],
      [new Error('Request failed with status code 502'), /服务|繁忙|稍后/],
      [new Error('Request failed with status code 403'), /权限/],
      [new Error('stream failed: 500'), /服务|助手|稍后/],
      [new Error('stream error'), /助手|稍后/],
      [new Error('no result'), /助手|稍后/],
      [new TypeError("Cannot read properties of undefined (reading '0')"), /稍后|重试|失败/],
      [new SyntaxError('Unexpected token < in JSON at position 0'), /数据|稍后|重试|失败/],
      [new ApiError({ code: 50001, message: '50001', traceId: 't', timestamp: '2026-12-26T00:00:00Z' }), /格式|填写|检查/],
      [new ApiError({ code: 50005, message: 'IP-409-001', traceId: 't', timestamp: '2026-12-26T00:00:00Z' }), /状态/],
      [new ApiError({ code: 50007, message: 'VERSION_CONFLICT', traceId: 't', timestamp: '2026-12-26T00:00:00Z' }), /版本|刷新/],
      [new ApiError({ code: 50010, message: '外部服务调用失败 HTTP 502', traceId: 't', timestamp: '2026-12-26T00:00:00Z' }), /外部服务|不可用|稍后/],
      [new ApiError({ code: 50010, message: '外部服务业务失败 code=45001', traceId: 't', timestamp: '2026-12-26T00:00:00Z' }), /外部服务|失败|稍后/],
      [new Error('Bad Gateway'), /服务|稍后|重试/],
    ]

    for (const [err, expected] of cases) {
      const msg = toUserErrorMessage(err, '操作未能完成，请稍后重试')
      expect(msg).toMatch(expected)
      expect(msg).toMatch(/[\u4e00-\u9fa5]/)
      expect(msg).not.toMatch(/5000\d|5001\d|IP-\d{3}-\d{3}|HTTP\s*\d{3}|code=\d+|stream failed|Failed to fetch|TypeError|SyntaxError|Bad Gateway/i)
    }
  })

  it('净化中英混杂的字段名/状态码/接口编号，同时保留真实住院号、病历号与常见医学单位', () => {
    expect(humanizeErrorMessage('存在警告，签名前必须填写 overrideReason')).toContain('放行说明')
    expect(humanizeErrorMessage('存在警告，签名前必须填写 overrideReason')).toContain('存在警告')
    expect(humanizeErrorMessage('存在警告，签名前必须填写 overrideReason')).not.toContain('overrideReason')

    expect(humanizeErrorMessage('自动离院必须提供告知书签字引用（consentDocRef）')).toContain('告知书')
    expect(humanizeErrorMessage('自动离院必须提供告知书签字引用（consentDocRef）')).not.toContain('consentDocRef')

    expect(humanizeErrorMessage('version 必填且不能为负')).toContain('数据版本')
    expect(humanizeErrorMessage('version 必填且不能为负')).not.toMatch(/\bversion\b/)

    expect(humanizeErrorMessage('COM-12 文件服务暂不可用')).toContain('文件服务')
    expect(humanizeErrorMessage('COM-12 文件服务暂不可用')).not.toContain('COM-12')

    expect(humanizeErrorMessage('患者已有预留或占用床位，转床请使用 TRANSFER')).toContain('转床')
    expect(humanizeErrorMessage('患者已有预留或占用床位，转床请使用 TRANSFER')).not.toContain('TRANSFER')

    expect(humanizeErrorMessage('50005：费用处于 REFUND_PENDING 状态，请等待退款完成')).toContain('退款处理中')
    expect(humanizeErrorMessage('50005：费用处于 REFUND_PENDING 状态，请等待退款完成')).not.toMatch(/50005|REFUND_PENDING/)

    // 真实临床单号、金额、床位号与医学缩写必须完整保留，不得误伤
    const clinical = humanizeErrorMessage('患者已在院（住院号 IP-20261224-1001，病历 EMR-20261223-1305），收缩压 180mmHg，胸部CT 已开立')
    expect(clinical).toContain('IP-20261224-1001')
    expect(clinical).toContain('EMR-20261223-1305')
    expect(clinical).toContain('180mmHg')
    expect(clinical).toContain('CT')
    expect(humanizeErrorMessage('费用 50012.50 元待核对')).toContain('50012.50')
    expect(humanizeErrorMessage('床位 50001 已占用')).toContain('50001')
    expect(humanizeErrorMessage('500012元费用异常')).toContain('500012')
  })

  it('clinicalAsync.toErrorMessage、formatDischargeError 与客户端底层不再输出英文或裸错误码', () => {
    const apiErr = new ApiError({
      code: InpatientErrorCode.STATE_CONFLICT,
      message: '50005：请先处理 REFUND_PENDING 费用',
      traceId: 'trace-1',
      timestamp: '2026-12-26T00:00:00Z',
    })
    const asyncMsg = toErrorMessage(apiErr, '操作失败')
    expect(asyncMsg).toContain('退款处理中')
    expect(asyncMsg).not.toMatch(/50005|REFUND_PENDING/)

    const dischargeMsg = formatDischargeError(new ApiError({
      code: InpatientErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE,
      message: '',
      traceId: 'trace-2',
      timestamp: '2026-12-26T00:00:00Z',
    }))
    expect(dischargeMsg).toContain('退款处理中')
    expect(dischargeMsg).not.toMatch(/50010|REFUND_PENDING/)

    for (const rawDetail of ['Bad Gateway', 'timeout of 15000ms exceeded', '外部服务调用失败 HTTP 502']) {
      const extMsg = formatDischargeError(new ApiError({
        code: InpatientErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE,
        message: rawDetail,
        traceId: 'trace-ext',
        timestamp: '2026-12-26T00:00:00Z',
      }))
      expect(extMsg).toContain('退款处理中')
      expect(extMsg).not.toMatch(/Bad Gateway|timeout|HTTP\s*502|50010|REFUND_PENDING/i)
    }

    const clientSrc = readSrc('api/client.ts')
    expect(clientSrc).not.toContain('stream failed:')
    expect(clientSrc).not.toContain('HTTP ${error.response.status} 响应无法识别')

    const dialogsSrc = readSrc('components/discharge/DischargeDialogs.vue')
    expect(dialogsSrc).not.toContain('（50010）')

    const assistantSrc = readSrc('composables/usePersonalAssistant.ts')
    expect(assistantSrc).not.toContain("throw new Error('stream error')")
    expect(assistantSrc).not.toContain("throw new Error('no result')")

    const advConfigSrc = readSrc('composables/useAdvancedConfig.ts')
    expect(advConfigSrc).not.toContain('GUIDELINE、DRUG_KB 或 QC_RULE')
    expect(advConfigSrc).not.toContain('DRAFT、ACTIVE 或 DEPRECATED')
  })
})
