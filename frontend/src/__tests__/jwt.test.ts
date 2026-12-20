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
})
