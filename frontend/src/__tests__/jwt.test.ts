import { describe, expect, it } from 'vitest'
import { JwtRejected, parseAccessToken, sessionTokenUsable } from '../utils/jwt'

function tokenFor(payload: Record<string, unknown>): string {
  return `${segment({ alg: 'HS256' })}.${segment(payload)}.sig`
}

function segment(value: unknown): string {
  const bytes = new TextEncoder().encode(JSON.stringify(value))
  let binary = ''
  bytes.forEach((byte) => {
    binary += String.fromCharCode(byte)
  })
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '')
}

describe('jwt', () => {
  const now = 1_800_000_000

  it('decodes utf-8 claims and strips a Bearer prefix', () => {
    const parsed = parseAccessToken(`Bearer ${tokenFor({
      sub: 'U-1',
      username: '张三',
      roles: ['ADMIN'],
      wards: ['W01'],
      departmentId: '1001',
      exp: now + 60,
    })}`, now)
    expect(parsed.username).toBe('张三')
    expect(parsed.roles).toEqual(['ADMIN'])
    expect(parsed.token.startsWith('Bearer')).toBe(false)
    expect(parsed.wardIds).toEqual(['W01'])
  })

  it('rejects expired, not-yet-valid, malformed and role-less tokens', () => {
    expect(() => parseAccessToken(tokenFor({ username: '张三', roles: ['NURSE'], exp: now - 1 }), now))
      .toThrow(JwtRejected)
    expect(() => parseAccessToken(tokenFor({ username: '张三', roles: ['NURSE'], nbf: now + 30, exp: now + 60 }), now))
      .toThrow(/尚未生效/)
    expect(() => parseAccessToken('not-a-jwt', now)).toThrow(/三段/)
    expect(() => parseAccessToken(tokenFor({ username: '张三', exp: now + 60 }), now)).toThrow(/角色/)
    expect(sessionTokenUsable(tokenFor({ roles: ['ADMIN'], exp: now - 5 }), now)).toBe(false)
    expect(sessionTokenUsable('opaque-test-token', now)).toBe(true)
  })

  it('accepts an unexpired Yu-issued role-less token for session restore only', () => {
    const yuToken = tokenFor({ iss: 'carelink-yu', sub: '1001', username: '张三', exp: now + 3600 })
    // 刷新恢复会话可用（角色来自登录响应并存于 sessionStorage）
    expect(sessionTokenUsable(yuToken, now)).toBe(true)
    expect(sessionTokenUsable(`Bearer ${yuToken}`, now)).toBe(true)
    // 手动粘贴登录仍严格要求角色，不放行无角色令牌
    expect(() => parseAccessToken(yuToken, now)).toThrow(/角色/)
  })

  it('accepts an unexpired Yu SSO workspace token for session restore only', () => {
    const workspaceToken = tokenFor({
      iss: 'carelink-yu-sso',
      aud: ['SHEN'],
      sub: '1003',
      target: 'outpatient',
      exp: now + 7200,
    })
    expect(sessionTokenUsable(workspaceToken, now)).toBe(true)
    expect(sessionTokenUsable(tokenFor({
      iss: 'carelink-yu-sso', sub: '1003', target: 'inpatient', exp: now + 7200,
    }), now)).toBe(true)
    expect(sessionTokenUsable(tokenFor({
      iss: 'carelink-yu-sso', sub: '1003', target: 'exam', exp: now + 7200,
    }), now)).toBe(false)
    expect(sessionTokenUsable(tokenFor({
      iss: 'carelink-yu-sso', sub: '1003', target: 'outpatient', exp: now - 1,
    }), now)).toBe(false)
    expect(() => parseAccessToken(workspaceToken, now)).toThrow(/角色/)
  })

  it('rejects expired, not-yet-valid, foreign-issuer and exp-less role-less tokens', () => {
    expect(sessionTokenUsable(tokenFor({ iss: 'carelink-yu', sub: '1', exp: now - 1 }), now)).toBe(false)
    expect(sessionTokenUsable(tokenFor({ iss: 'carelink-yu', sub: '1', nbf: now + 30, exp: now + 60 }), now)).toBe(false)
    expect(sessionTokenUsable(tokenFor({ iss: 'other-issuer', sub: '1', exp: now + 60 }), now)).toBe(false)
    expect(sessionTokenUsable(tokenFor({ sub: '1', exp: now + 60 }), now)).toBe(false)
    expect(sessionTokenUsable(tokenFor({ iss: 'carelink-yu', sub: '1' }), now)).toBe(false)
    // 带 roles claim 但无有效角色的令牌不走余组放行路径
    expect(sessionTokenUsable(tokenFor({ iss: 'carelink-yu', sub: '1', roles: [], exp: now + 60 }), now)).toBe(false)
    expect(sessionTokenUsable(tokenFor({ iss: 'carelink-yu', sub: '1', roles: ['PATIENT'], exp: now + 60 }), now)).toBe(false)
  })
})
