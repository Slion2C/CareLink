import { describe, expect, it } from 'vitest'
import { formatDurationSeconds, modelDisplayLabel } from '../api/ai'
import { readFileSync } from 'node:fs'

const unifiedAiAssistantSource = readFileSync(new URL('../components/UnifiedAiAssistant.vue', import.meta.url), 'utf8')
const aiAssistantDrawerSource = readFileSync(new URL('../components/AiAssistantDrawer.vue', import.meta.url), 'utf8')
const profileSource = readFileSync(new URL('../views/ProfileView.vue', import.meta.url), 'utf8')

describe('assistant duration and model name display', () => {
  it('formats millisecond durations as seconds with one decimal', () => {
    // 1484ms 应显示 1.5s，而不是把毫秒当秒的 1484.2s
    expect(formatDurationSeconds(1484)).toBe('1.5')
    expect(formatDurationSeconds(1200)).toBe('1.2')
    // 后端 long 序列化为字符串，流式 step.durationMs 实测为 "1919"
    expect(formatDurationSeconds('1919')).toBe('1.9')
    expect(formatDurationSeconds('abc')).toBe('0.0')
    expect(formatDurationSeconds(0)).toBe('0.0')
    expect(formatDurationSeconds(null)).toBe('0.0')
    expect(formatDurationSeconds(undefined)).toBe('0.0')
    expect(formatDurationSeconds(-500)).toBe('0.0')
    expect(formatDurationSeconds(Number.NaN)).toBe('0.0')
  })

  it('labels real models by identifier and degraded paths uniformly', () => {
    expect(modelDisplayLabel('deepseek-chat')).toBe('deepseek-chat')
    expect(modelDisplayLabel(' stub ')).toBe('规则/模拟降级')
    expect(modelDisplayLabel('rule')).toBe('规则/模拟降级')
    expect(modelDisplayLabel(null)).toBe('模型待确定')
    expect(modelDisplayLabel('')).toBe('模型待确定')
  })

  it('assistant surfaces use the shared helpers instead of inline conversion', () => {
    expect(unifiedAiAssistantSource).toContain('formatDurationSeconds')
    expect(unifiedAiAssistantSource).toContain('modelDisplayLabel(turn.modelName)')
    expect(unifiedAiAssistantSource).not.toContain('durationMs / 1000')
    expect(aiAssistantDrawerSource).toContain('modelDisplayLabel(assistant.assistant.generation.modelName)')
    expect(aiAssistantDrawerSource).toContain('modelDisplayLabel(assistant.assistant.recommendation.modelName)')
    expect(profileSource).toContain('formatDurationSeconds(item.durationMs)')
    expect(profileSource).not.toContain('durationMs / 1000')
  })
})
