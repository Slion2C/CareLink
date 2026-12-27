import axios, { type AxiosRequestConfig } from 'axios'
import { InpatientErrorCode, type ApiResponse } from '../types/api'

const REQUEST_ID_HEADER = 'X-Request-Id'
const IDEMPOTENCY_HEADER = 'Idempotency-Key'

/** 传输失败或信封无法识别时使用。不占用 50001～50012。 */
export const TRANSPORT_FAILURE_CODE = 0

type TokenProvider = () => string | null | undefined
type UnauthorizedHandler = () => void

let tokenProvider: TokenProvider | null = null
const unauthorizedHandlers = new Set<UnauthorizedHandler>()

export class ApiError extends Error {
  readonly code: number
  readonly traceId: string
  readonly timestamp: string

  constructor(payload: Pick<ApiResponse<unknown>, 'code' | 'message' | 'traceId' | 'timestamp'>) {
    super(payload.message)
    this.name = 'ApiError'
    this.code = payload.code
    this.traceId = payload.traceId
    this.timestamp = payload.timestamp
    Object.setPrototypeOf(this, new.target.prototype)
  }
}

export function setTokenProvider(provider: TokenProvider | null): void {
  tokenProvider = provider
}

export function onUnauthorized(handler: UnauthorizedHandler): () => void {
  unauthorizedHandlers.add(handler)
  return () => {
    unauthorizedHandlers.delete(handler)
  }
}

export function resetApiClientForTests(): void {
  tokenProvider = null
  unauthorizedHandlers.clear()
}

export function unwrapApiResponse<T>(payload: ApiResponse<T>): T {
  if (!isApiEnvelope(payload)) {
    throw invalidEnvelope(payload)
  }
  if (payload.code !== 200) {
    throw new ApiError(payload)
  }
  return payload.data
}

export function buildWriteHeaders(idempotencyKey?: string | null, requestId?: string | null): Record<string, string> {
  return {
    [REQUEST_ID_HEADER]: resolveRequestId(requestId),
    [IDEMPOTENCY_HEADER]: resolveIdempotencyKey(idempotencyKey),
  }
}

/**
 * 分接口超时预算（与后端收敛口径对齐，前端不得先于后端掐断）：
 * - 普通接口 15s（后端 Feign 读超时 10s 量级）；
 * - AI 同步接口 75s（后端单次模型调用上限 60s + 编排开销）；
 * - 助手对话 180s（后端总预算约 150s、SSE emitter 165s，前端最后兜底）。
 */
export const DEFAULT_TIMEOUT_MS = 15_000
export const AI_TIMEOUT_MS = 75_000
export const ASSISTANT_TIMEOUT_MS = 180_000

const AI_PATH_PATTERN = /\/ai\/|recommendations?(\?|$|\/)|handover-report/

export function timeoutForUrl(url: string): number {
  if (url.includes('/ai/assistant/chat')) {
    return ASSISTANT_TIMEOUT_MS
  }
  if (AI_PATH_PATTERN.test(url)) {
    return AI_TIMEOUT_MS
  }
  return DEFAULT_TIMEOUT_MS
}

function withTimeout(url: string, config?: AxiosRequestConfig): AxiosRequestConfig {
  return { ...config, timeout: config?.timeout ?? timeoutForUrl(url) }
}

export const http = axios.create({
  baseURL: import.meta.env.VITE_API_BASE_URL || '/api/inpatient/v1',
  timeout: DEFAULT_TIMEOUT_MS,
})

http.interceptors.request.use((config) => {
  const currentRequestId = config.headers.get(REQUEST_ID_HEADER)
  if (currentRequestId == null || currentRequestId === '') {
    config.headers.set(REQUEST_ID_HEADER, createRequestId())
  }
  const token = tokenProvider?.()
  // 调用方显式指定 Authorization（如演示沙箱 ADMIN token）时不覆盖会话 token。
  const existingAuth = config.headers.get('Authorization')
  if (typeof token === 'string' && token.length > 0 && (existingAuth == null || existingAuth === '')) {
    config.headers.set('Authorization', `Bearer ${token}`)
  }
  return config
})

http.interceptors.response.use(
  (response) => response,
  async (error: unknown) => {
    if (!axios.isAxiosError(error)) {
      return Promise.reject(error)
    }
    if (!error.response) {
      const timedOut = error.code === 'ECONNABORTED'
      return Promise.reject(new ApiError({
        code: TRANSPORT_FAILURE_CODE,
        message: timedOut ? '请求超时' : '网络不可用',
        traceId: '',
        timestamp: new Date().toISOString(),
      }))
    }
    const body = await readErrorBody(error.response.data)
    if (isApiEnvelope(body)) {
      if (error.response.status === 401 || body.code === InpatientErrorCode.UNAUTHORIZED) {
        notifyUnauthorized()
      }
      return Promise.reject(new ApiError({
        code: body.code,
        message: typeof body.message === 'string' ? body.message : '',
        traceId: typeof body.traceId === 'string' ? body.traceId : '',
        timestamp: typeof body.timestamp === 'string' ? body.timestamp : '',
      }))
    }
    if (error.response.status === 401) {
      notifyUnauthorized()
      return Promise.reject(new ApiError({
        code: InpatientErrorCode.UNAUTHORIZED,
        message: '未登录或登录已失效',
        traceId: '',
        timestamp: new Date().toISOString(),
      }))
    }
    const status = error.response.status
    return Promise.reject(new ApiError({
      code: TRANSPORT_FAILURE_CODE,
      message: status === 403
        ? '当前账号暂无此操作权限'
        : status === 404
          ? '未找到对应服务或记录，请刷新后重试'
          : status >= 500
            ? '服务暂时繁忙，请稍后重试'
            : '服务响应异常，请稍后重试',
      traceId: '',
      timestamp: new Date().toISOString(),
    }))
  },
)

/** SSE 流式 POST：逐事件回调（event 名 + JSON data），用于 AI 助手流式输出。 */
export async function apiStream(
  url: string,
  body: unknown,
  onEvent: (event: string, data: unknown) => void,
  options?: { signal?: AbortSignal },
): Promise<void> {
  const externalSignal = options?.signal
  if (externalSignal?.aborted) {
    const error = new Error('Aborted')
    error.name = 'AbortError'
    throw error
  }
  const base = import.meta.env.VITE_API_BASE_URL || '/api/inpatient/v1'
  const token = tokenProvider?.()
  const controller = new AbortController()
  const onExternalAbort = () => controller.abort()
  externalSignal?.addEventListener('abort', onExternalAbort, { once: true })
  const timer = setTimeout(() => controller.abort(), ASSISTANT_TIMEOUT_MS)
  try {
    const response = await fetch(`${base}${url}`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'text/event-stream',
        [REQUEST_ID_HEADER]: createRequestId(),
        [IDEMPOTENCY_HEADER]: resolveIdempotencyKey(),
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
      },
      body: JSON.stringify(body),
      signal: controller.signal,
    })
    if (response.status === 401) {
      notifyUnauthorized()
      throw new Error('登录已失效，请重新登录')
    }
    if (!response.ok || !response.body) {
      if (response.status === 403) {
        throw new Error('当前账号暂无此操作权限')
      }
      if (response.status >= 500) {
        throw new Error('智能助手服务暂时繁忙，请稍后重试')
      }
      throw new Error('智能助手请求失败，请稍后重试')
    }
    const reader = response.body.getReader()
    const decoder = new TextDecoder()
    let buffer = ''
    const dispatch = (block: string) => {
      let event = 'message'
      const dataLines: string[] = []
      for (const line of block.split('\n')) {
        if (line.startsWith('event:')) event = line.slice(6).trim()
        else if (line.startsWith('data:')) dataLines.push(line.slice(5).trim())
      }
      if (!dataLines.length) return
      let data: unknown
      try {
        data = JSON.parse(dataLines.join('\n'))
      } catch {
        return
      }
      onEvent(event, data)
    }
    for (;;) {
      const { done, value } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true }).replace(/\r\n/g, '\n')
      let index = buffer.indexOf('\n\n')
      while (index >= 0) {
        dispatch(buffer.slice(0, index))
        buffer = buffer.slice(index + 2)
        index = buffer.indexOf('\n\n')
      }
    }
    if (buffer.trim()) dispatch(buffer)
  } finally {
    clearTimeout(timer)
    externalSignal?.removeEventListener('abort', onExternalAbort)
  }
}

export async function apiGet<T>(url: string, config?: AxiosRequestConfig): Promise<T> {
  const response = await http.get<ApiResponse<T>>(url, withTimeout(url, config))
  return unwrapApiResponse(response.data)
}

export async function apiPost<T>(
  url: string,
  body: unknown,
  idempotencyKey?: string | null,
  config?: AxiosRequestConfig,
): Promise<T> {
  const response = await http.post<ApiResponse<T>>(url, body, {
    ...withTimeout(url, config),
    headers: { ...config?.headers, ...buildWriteHeaders(idempotencyKey) },
  })
  return unwrapApiResponse(response.data)
}

export async function apiPut<T>(
  url: string,
  body: unknown,
  idempotencyKey?: string | null,
  config?: AxiosRequestConfig,
): Promise<T> {
  const response = await http.put<ApiResponse<T>>(url, body, {
    ...withTimeout(url, config),
    headers: { ...config?.headers, ...buildWriteHeaders(idempotencyKey) },
  })
  return unwrapApiResponse(response.data)
}

export async function apiPatch<T>(
  url: string,
  body: unknown,
  idempotencyKey?: string | null,
  config?: AxiosRequestConfig,
): Promise<T> {
  const response = await http.patch<ApiResponse<T>>(url, body, {
    ...withTimeout(url, config),
    headers: { ...config?.headers, ...buildWriteHeaders(idempotencyKey) },
  })
  return unwrapApiResponse(response.data)
}

export interface BlobDownload {
  blob: Blob
  fileName: string
  contentType: string
}

export async function apiGetBlob(url: string, config?: AxiosRequestConfig): Promise<BlobDownload> {
  const response = await http.get<Blob>(url, { ...withTimeout(url, config), responseType: 'blob' })
  const contentType = headerValue(response.headers, 'content-type') || response.data.type || ''
  return {
    blob: response.data,
    fileName: fileNameFromDisposition(headerValue(response.headers, 'content-disposition')),
    contentType,
  }
}

/** 内部工具走站点根路径，避免拼到 /api/inpatient/v1。 */
export async function apiInternalPost<T>(url: string, body: unknown, idempotencyKey?: string | null): Promise<T> {
  const response = await http.post<ApiResponse<T>>(url, body, {
    ...withTimeout(url),
    baseURL: '',
    headers: buildWriteHeaders(idempotencyKey),
  })
  return unwrapApiResponse(response.data)
}

function resolveIdempotencyKey(idempotencyKey?: string | null): string {
  if (idempotencyKey == null) {
    return createRequestId()
  }
  if (idempotencyKey.length < 1 || idempotencyKey.length > 64) {
    throw new ApiError({
      code: InpatientErrorCode.INVALID_PARAMETER,
      message: '防重提交标识格式无效，请刷新页面后重试（长度需为 1～64 个字符）',
      traceId: '',
      timestamp: new Date().toISOString(),
    })
  }
  return idempotencyKey
}

function resolveRequestId(requestId?: string | null): string {
  if (requestId == null || requestId.length === 0) {
    return createRequestId()
  }
  return requestId
}

function createRequestId(): string {
  const randomUuid = globalThis.crypto?.randomUUID?.()
  const raw = randomUuid ?? `${Date.now().toString(16)}${Math.random().toString(16).slice(2)}`
  const compact = raw.replace(/-/g, '')
  return compact.length >= 1 ? compact.slice(0, 64) : 'req'
}

function isApiEnvelope(payload: unknown): payload is ApiResponse<unknown> {
  if (!payload || typeof payload !== 'object') {
    return false
  }
  const record = payload as Record<string, unknown>
  return Number.isInteger(record.code)
    && typeof record.message === 'string'
    && typeof record.traceId === 'string'
    && typeof record.timestamp === 'string'
}

function invalidEnvelope(payload: unknown): ApiError {
  const record = payload && typeof payload === 'object' ? payload as Record<string, unknown> : {}
  return new ApiError({
    code: TRANSPORT_FAILURE_CODE,
    message: '服务返回数据格式异常，请稍后重试',
    traceId: typeof record.traceId === 'string' ? record.traceId : '',
    timestamp: typeof record.timestamp === 'string' ? record.timestamp : '',
  })
}

async function readErrorBody(data: unknown): Promise<unknown> {
  if (typeof Blob !== 'undefined' && data instanceof Blob) {
    try {
      return parseBody(await data.text())
    } catch {
      return data
    }
  }
  return parseBody(data)
}

function headerValue(headers: unknown, name: string): string {
  if (!headers || typeof headers !== 'object') {
    return ''
  }
  const reader = headers as { get?: (key: string) => unknown }
  if (typeof reader.get === 'function') {
    const value = reader.get(name) ?? reader.get(name.toLowerCase())
    return value == null ? '' : String(value)
  }
  const record = headers as Record<string, unknown>
  const value = record[name] ?? record[name.toLowerCase()]
  return value == null ? '' : String(value)
}

function fileNameFromDisposition(value: string): string {
  const encoded = /filename\*=UTF-8''([^;]+)/i.exec(value)
  if (encoded?.[1]) {
    try {
      return decodeURIComponent(encoded[1])
    } catch {
      return encoded[1]
    }
  }
  const plain = /filename="?([^";]+)"?/i.exec(value)
  return plain?.[1]?.trim() || 'download'
}

function parseBody(data: unknown): unknown {
  if (typeof data !== 'string') {
    return data
  }
  try {
    return JSON.parse(data) as unknown
  } catch {
    return data
  }
}

function notifyUnauthorized(): void {
  for (const handler of [...unauthorizedHandlers]) {
    try {
      handler()
    } catch {
      // 钩子失败不能挡住原始 ApiError。
    }
  }
}
