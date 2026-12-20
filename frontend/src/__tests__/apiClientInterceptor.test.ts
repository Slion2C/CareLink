import { afterEach, describe, expect, it } from 'vitest';
import axios, { AxiosError, type InternalAxiosRequestConfig } from 'axios';
import {
  ApiError,
  TRANSPORT_FAILURE_CODE,
  apiGet,
  buildWriteHeaders,
  http,
  onUnauthorized,
  resetApiClientForTests,
  setTokenProvider,
  unwrapApiResponse,
} from '../api/client';
import { InpatientErrorCode } from '../types/api';

afterEach(() => {
  resetApiClientForTests();
  http.defaults.adapter = undefined;
});

describe('API client interceptors', () => {
  it('turns HTTP 409 with code 50008 into ApiError', async () => {
    installError(409, {
      code: 50008,
      message: '幂等键复用但请求体不一致',
      data: null,
      traceId: 'tr-409',
      timestamp: '2026-12-20T09:00:00Z',
    });

    await expect(apiGet('/orders')).rejects.toMatchObject({
      name: 'ApiError',
      code: 50008,
      traceId: 'tr-409',
      message: '幂等键复用但请求体不一致',
    });
  });

  it('turns HTTP 401 with code 50002 into ApiError and notifies once', async () => {
    let calls = 0;
    onUnauthorized(() => {
      calls += 1;
    });
    installError(401, {
      code: InpatientErrorCode.UNAUTHORIZED,
      message: '未登录或登录已失效',
      data: null,
      traceId: 'tr-401',
      timestamp: '2026-12-20T09:00:00Z',
    });

    await expect(apiGet('/secure')).rejects.toMatchObject({
      code: 50002,
      traceId: 'tr-401',
    });
    expect(calls).toBe(1);
  });

  it('passes traceId through on HTTP 500', async () => {
    installError(500, {
      code: 50012,
      message: '内部错误',
      data: null,
      traceId: 'tr-500',
      timestamp: '2026-12-20T09:00:01Z',
    });

    const error = await apiGet('/boom').then(() => null, (caught: unknown) => caught);
    expect(error).toBeInstanceOf(ApiError);
    expect((error as ApiError).code).toBe(50012);
    expect((error as ApiError).traceId).toBe('tr-500');
  });

  it('does not invent business codes for network or timeout failures', async () => {
    http.defaults.adapter = async (config) => Promise.reject(new AxiosError('Network Error', 'ERR_NETWORK', config));
    const network = await apiGet('/offline').then(() => null, (caught: unknown) => caught);
    expect(network).toBeInstanceOf(ApiError);
    expect((network as ApiError).code).toBe(TRANSPORT_FAILURE_CODE);
    expect((network as ApiError).message).toBe('网络不可用');

    http.defaults.adapter = async (config) => Promise.reject(new AxiosError('timeout', 'ECONNABORTED', config));
    const timeout = await apiGet('/slow').then(() => null, (caught: unknown) => caught);
    expect(timeout).toBeInstanceOf(ApiError);
    expect((timeout as ApiError).code).toBe(TRANSPORT_FAILURE_CODE);
    expect((timeout as ApiError).message).toBe('请求超时');
    expect(businessCodes()).not.toContain(TRANSPORT_FAILURE_CODE);
  });

  it('writes Authorization only when the token provider returns a non-empty token', async () => {
    const seen: string[] = [];
    http.defaults.adapter = async (config) => {
      const value = config.headers.get('Authorization');
      seen.push(value == null ? '' : String(value));
      return ok(config);
    };

    setTokenProvider(() => 'secret-token');
    await apiGet('/health');
    setTokenProvider(() => null);
    await apiGet('/health');
    setTokenProvider(() => '');
    await apiGet('/health');

    expect(seen).toEqual(['Bearer secret-token', '', '']);
  });

  it('rejects an explicit illegal idempotency key and keeps a supplied X-Request-Id', async () => {
    expect(() => buildWriteHeaders('')).toThrowError(ApiError);
    expect(() => buildWriteHeaders('k'.repeat(65))).toThrowError(/1～64/);
    expect(() => buildWriteHeaders(null)).not.toThrow();

    const auto = buildWriteHeaders();
    expect(auto['Idempotency-Key'].length).toBeGreaterThanOrEqual(1);
    expect(auto['Idempotency-Key'].length).toBeLessThanOrEqual(64);

    const headers = buildWriteHeaders('idem-ok-1', 'trace-keep-9');
    let requestId = '';
    http.defaults.adapter = async (config) => {
      requestId = String(config.headers.get('X-Request-Id'));
      return ok(config);
    };
    await http.post('/demo', { a: 1 }, { headers });
    expect(requestId).toBe('trace-keep-9');
    expect(headers['X-Request-Id']).toBe('trace-keep-9');
  });

  it('rejects a payload that is not an integer-code envelope', () => {
    expect(() => unwrapApiResponse(null as never)).toThrowError(ApiError);
    try {
      unwrapApiResponse({ code: '0', message: 'bad', data: null, traceId: 'tr-bad', timestamp: 'ts' } as never);
    } catch (error) {
      expect(error).toBeInstanceOf(ApiError);
      expect((error as ApiError).code).toBe(TRANSPORT_FAILURE_CODE);
      expect((error as ApiError).traceId).toBe('tr-bad');
      expect(businessCodes()).not.toContain((error as ApiError).code);
    }
  });
});

function installError(status: number, data: unknown) {
  http.defaults.adapter = async (config) => Promise.reject(new AxiosError(
    'request failed',
    'ERR_BAD_RESPONSE',
    config,
    null,
    {
      data,
      status,
      statusText: String(status),
      headers: {},
      config,
    },
  ));
}

function ok(config: InternalAxiosRequestConfig) {
  return {
    data: {
      code: 200,
      message: '成功',
      data: { ok: true },
      traceId: 'tr-ok',
      timestamp: '2026-12-20T09:00:00Z',
    },
    status: 200,
    statusText: 'OK',
    headers: {},
    config,
  };
}

function businessCodes(): number[] {
  return Object.values(InpatientErrorCode);
}
