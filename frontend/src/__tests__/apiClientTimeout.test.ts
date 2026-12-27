import { describe, expect, it } from 'vitest';
import {
  AI_TIMEOUT_MS,
  ASSISTANT_TIMEOUT_MS,
  DEFAULT_TIMEOUT_MS,
  timeoutForUrl,
} from '../api/client';

describe('分接口超时预算', () => {
  it('普通接口 15s', () => {
    expect(timeoutForUrl('/encounters')).toBe(DEFAULT_TIMEOUT_MS);
    expect(timeoutForUrl('/encounters/1/orders')).toBe(15_000);
    expect(timeoutForUrl('/wards/1/workload')).toBe(15_000);
  });

  it('AI 同步接口放宽到 75s（后端单次模型调用上限 60s）', () => {
    expect(timeoutForUrl('/encounters/1/ai/emr-generations')).toBe(AI_TIMEOUT_MS);
    expect(timeoutForUrl('/encounters/1/ai/intents')).toBe(75_000);
    expect(timeoutForUrl('/encounters/1/ai/order-pre-reviews')).toBe(75_000);
    expect(timeoutForUrl('/ai/intents/1/confirm')).toBe(75_000);
    expect(timeoutForUrl('/encounters/1/doctor-recommendations')).toBe(75_000);
    expect(timeoutForUrl('/admission-applications/1/placement-recommendations')).toBe(75_000);
    expect(timeoutForUrl('/wards/1/handover-report')).toBe(75_000);
    expect(timeoutForUrl('/wards/1/nurse-assignment-recommendation')).toBe(75_000);
  });

  it('助手对话 180s，不被前端先掐（后端总预算约 150s、SSE 165s）', () => {
    expect(timeoutForUrl('/ai/assistant/chat')).toBe(ASSISTANT_TIMEOUT_MS);
    expect(timeoutForUrl('/ai/assistant/chat/stream')).toBe(180_000);
  });
});
