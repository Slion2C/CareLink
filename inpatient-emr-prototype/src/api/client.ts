import { appConfig } from '@/config'
import { mockHandlers } from './mockHandlers'

export async function apiRequest<T = any>(
  method: 'GET' | 'POST',
  path: string,
  body?: any,
  query?: Record<string, string>,
): Promise<T> {
  if (appConfig.useMock) {
    const key = `${method} ${path}`
    const handler = mockHandlers[key]
    if (!handler) {
      throw new Error(`[Mock] 未注册接口：${key}`)
    }
    return (await handler(body, query)) as T
  }

  const url = new URL(`${appConfig.apiBaseUrl}${path}`)
  if (query) {
    Object.entries(query).forEach(([k, v]) => url.searchParams.set(k, v))
  }
  const resp = await fetch(url.toString(), {
    method,
    headers: { 'Content-Type': 'application/json' },
    body: body ? JSON.stringify(body) : undefined,
  })
  if (!resp.ok) throw new Error(`请求失败 (${resp.status})`)
  return (await resp.json()) as T
}
