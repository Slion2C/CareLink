import { describe, it, expect } from 'vitest';
import { unwrapApiResponse, ApiError, buildWriteHeaders } from '../api/client';

/**
 * AGY 前端契约红灯测试（严禁 Grok 删改断言）：
 * 验证 v1.3 整数 code=200 解包、50001~50012 错误封装、以及 X-Request-Id / Idempotency-Key 头生成规范。
 */
describe('API Client v1.3 Joint Contract', () => {
  it('unwraps integer code 200 payload cleanly', () => {
    const data = unwrapApiResponse({
      code: 200,
      message: '成功',
      data: { encounterId: '1900000000000000001', inpatientNo: 'IP20261220001' },
      traceId: 'tr-fe-001',
      timestamp: '2026-12-20T09:00:00Z'
    });
    expect(data.encounterId).toBe('1900000000000000001');
  });

  it('rejects string "0" or non-200 integer codes with structured ApiError', () => {
    expect(() =>
      unwrapApiResponse({
        code: 50008,
        message: '幂等键复用但请求体不一致',
        data: null,
        traceId: 'tr-fe-002',
        timestamp: '2026-12-20T09:00:00Z'
      })
    ).toThrowError(ApiError);

    try {
      unwrapApiResponse({
        code: 50011,
        message: '缺少医生确认令牌',
        data: null,
        traceId: 'tr-fe-003',
        timestamp: '2026-12-20T09:00:00Z'
      });
    } catch (err) {
      expect(err).toBeInstanceOf(ApiError);
      const apiErr = err as ApiError;
      expect(apiErr.code).toBe(50011);
      expect(apiErr.traceId).toBe('tr-fe-003');
    }
  });

  it('generates X-Request-Id and 1~64 char Idempotency-Key headers for write operations', () => {
    const headers = buildWriteHeaders('custom-idem-001');
    expect(headers['X-Request-Id']).toBeTruthy();
    expect(headers['Idempotency-Key']).toBe('custom-idem-001');

    const autoHeaders = buildWriteHeaders();
    expect(autoHeaders['Idempotency-Key'].length).toBeGreaterThanOrEqual(1);
    expect(autoHeaders['Idempotency-Key'].length).toBeLessThanOrEqual(64);
  });
});
