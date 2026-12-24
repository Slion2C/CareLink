import { afterEach, describe, expect, it, vi } from 'vitest'
import { apiStream, onUnauthorized, resetApiClientForTests, setTokenProvider } from '../api/client'

function sseResponse(chunks: string[], status = 200) {
  const encoder = new TextEncoder()
  const stream = new ReadableStream<Uint8Array>({
    start(controller) {
      for (const chunk of chunks) controller.enqueue(encoder.encode(chunk))
      controller.close()
    },
  })
  return { ok: status < 400, status, body: stream }
}

describe('apiStream SSE 解析', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
    resetApiClientForTests()
  })

  it('逐事件回调 step/token/done，跨 chunk 边界不丢', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => sseResponse([
      'event: step\ndata: {"type":"step","step":{"tool":"patient_info"}}\n',
      '\nevent: token\ndata: {"type":"token","delta":"你',
      '好"}\n\nevent: done\ndata: {"reply":"你好"}\n\n',
    ])))
    const events: Array<[string, unknown]> = []
    await apiStream('/ai/assistant/chat/stream', { message: 'hi' }, (e, d) => events.push([e, d]))
    expect(events.map(([e]) => e)).toEqual(['step', 'token', 'done'])
    expect((events[1][1] as { delta: string }).delta).toBe('你好')
  })

  it('兼容 CRLF 分隔', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => sseResponse([
      'event: done\r\ndata: {"reply":"ok"}\r\n\r\n',
    ])))
    const events: string[] = []
    await apiStream('/x', {}, (e) => events.push(e))
    expect(events).toEqual(['done'])
  })

  it('回调抛错向外传播（error 事件不被吞）', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => sseResponse([
      'event: error\ndata: {"message":"失败"}\n\n',
    ])))
    await expect(apiStream('/x', {}, () => { throw new Error('stream error') }))
      .rejects.toThrow('stream error')
  })

  it('401 触发未授权处理并抛错', async () => {
    const handler = vi.fn()
    onUnauthorized(handler)
    setTokenProvider(() => 'token')
    vi.stubGlobal('fetch', vi.fn(async () => sseResponse([], 401)))
    await expect(apiStream('/x', {}, () => {})).rejects.toThrow('登录已失效')
    expect(handler).toHaveBeenCalled()
  })
})
