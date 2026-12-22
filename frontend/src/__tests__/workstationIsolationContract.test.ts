import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import type { InternalAxiosRequestConfig } from 'axios'
import { routes, applyAuthGuards } from '../router'
import { homePathFor, loginPathFor, useAuthStore } from '../stores/auth'
import { http, resetApiClientForTests, setTokenProvider } from '../api/client'
import { OUTPATIENT_DOCTOR_ROLES, ROLE_CODES } from '../types/api'
import { JwtRejected, parseAccessToken } from '../utils/jwt'
import { useConsultations } from '../composables/useConsultations'

/**
 * AGY 门诊医生站与住院工作站双入口登录及路由隔离红灯契约测试（严禁编码实现方删改断言）：
 * 1. /login 与 /login/outpatient 双独立登录页路由并存，未登录访问 /outpatient 跳转 /login/outpatient；
 * 2. OUTPATIENT 会话拦截所有住院路由并重定向 /outpatient，仅放行 /outpatient、/consultations、/emr；
 * 3. INPATIENT 会话拦截 /outpatient 并重定向回住院首页，仅放行住院相关路由；
 * 4. 未指定 workspace 的既有会话与 10 角色 ROLE_CODES 向下兼容（原 7 角色保留）；
 * 5. JWT workstation 解析与门诊问病 loadLookups 不触发住院 encounters 请求。
 */

function segment(value: unknown): string {
  const bytes = new TextEncoder().encode(JSON.stringify(value))
  let binary = ''
  bytes.forEach((byte) => {
    binary += String.fromCharCode(byte)
  })
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '')
}

function tokenFor(payload: Record<string, unknown>): string {
  return `${segment({ alg: 'HS256' })}.${segment(payload)}.sig`
}

function okEnvelope(config: InternalAxiosRequestConfig, data: unknown) {
  return {
    data: {
      code: 200,
      message: '成功',
      data,
      traceId: 'tr-ws-ok',
      timestamp: '2026-12-22T01:00:00Z',
    },
    status: 200,
    statusText: 'OK',
    headers: {},
    config,
  }
}

describe('Dual Workstation Login & Isolation Frontend Contract', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  afterEach(() => {
    resetApiClientForTests()
    http.defaults.adapter = undefined
  })

  it('exposes separate /login and /login/outpatient routes while preserving 10 ROLE_CODES', async () => {
    expect(ROLE_CODES).toHaveLength(10)
    expect(OUTPATIENT_DOCTOR_ROLES).toEqual(['DOCTOR', 'RESIDENT', 'ATTENDING', 'CHIEF'])

    const router = createRouter({ history: createMemoryHistory(), routes })
    applyAuthGuards(router)

    await router.push('/login')
    await router.isReady()
    expect(router.currentRoute.value.path).toBe('/login')

    await router.push('/login/outpatient')
    expect(router.currentRoute.value.path).toBe('/login/outpatient')

    // 未登录访问 /outpatient 应跳到门诊专属登录页 /login/outpatient
    await router.push('/outpatient')
    expect(router.currentRoute.value.path).toBe('/login/outpatient')

    // 未登录访问住院路由应跳到住院登录页 /login
    await router.push('/beds')
    expect(router.currentRoute.value.path).toBe('/login')
  })

  it('strictly isolates OUTPATIENT session from all inpatient routes and isolates INPATIENT session from /outpatient', async () => {
    const router = createRouter({ history: createMemoryHistory(), routes })
    applyAuthGuards(router)
    const auth = useAuthStore()

    // 同一医生以门诊医生站登录
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-op',
      wardIds: [],
      departmentId: '1001',
      workspace: 'OUTPATIENT',
    })
    expect(auth.isOutpatientWorkspace).toBe(true)
    expect(auth.isInpatientWorkspace).toBe(false)
    expect(homePathFor(auth.roles, auth.workspace)).toBe('/outpatient')
    expect(loginPathFor(auth.workspace)).toBe('/login/outpatient')

    // 门诊会话访问所有住院与管理页面一律拦截重定向 /outpatient
    for (const blockedPath of ['/', '/admissions', '/beds', '/orders', '/nursing', '/qc', '/discharge', '/handover', '/config']) {
      await router.push(blockedPath)
      await router.isReady()
      expect(router.currentRoute.value.path).toBe('/outpatient')
    }

    // 门诊会话允许进入门诊医生站、门诊问病、门诊电子病历
    for (const allowedPath of ['/outpatient', '/consultations', '/emr']) {
      await router.push(allowedPath)
      expect(router.currentRoute.value.path).toBe(allowedPath)
    }

    // 已登录访问两个登录页均回跳当前工作站首页
    await router.push('/login')
    expect(router.currentRoute.value.path).toBe('/outpatient')
    await router.push('/login/outpatient')
    expect(router.currentRoute.value.path).toBe('/outpatient')

    // 同一医生切换到住院工作站登录
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-ip',
      wardIds: ['W01'],
      departmentId: '1001',
      workspace: 'INPATIENT',
    })
    expect(auth.isInpatientWorkspace).toBe(true)
    expect(auth.isOutpatientWorkspace).toBe(false)
    expect(homePathFor(auth.roles, auth.workspace)).toBe('/')
    expect(loginPathFor(auth.workspace)).toBe('/login')

    // 住院会话访问 /outpatient 被拦截回住院工作台 /
    await router.push('/outpatient')
    expect(router.currentRoute.value.path).toBe('/')

    // 住院会话正常访问住院与共享双轨页面
    for (const allowedInpatient of ['/', '/admissions', '/beds', '/orders', '/consultations', '/emr', '/handover']) {
      await router.push(allowedInpatient)
      expect(router.currentRoute.value.path).toBe(allowedInpatient)
    }
  })

  it('parses optional workstation JWT claim and avoids inpatient encounter lookups in OUTPATIENT consultations', async () => {
    const now = 1_800_000_000
    const opToken = parseAccessToken(tokenFor({
      sub: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      wards: [],
      departmentId: '1001',
      workstation: 'OUTPATIENT',
      exp: now + 600,
    }), now)
    expect(opToken.workstation).toBe('OUTPATIENT')

    const legacyToken = parseAccessToken(tokenFor({
      sub: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      wards: ['W01'],
      departmentId: '1001',
      exp: now + 600,
    }), now)
    expect(legacyToken.workstation).toBeNull()

    expect(() => parseAccessToken(tokenFor({
      sub: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      workstation: 'INVALID_WS',
      exp: now + 600,
    }), now)).toThrow(JwtRejected)

    // 门诊会话打开问病页时 loadLookups 不得调用住院 /encounters，只查模板
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-op',
      wardIds: [],
      departmentId: '1001',
      workspace: 'OUTPATIENT',
    })
    setTokenProvider(() => auth.token)
    const urls: string[] = []
    http.defaults.adapter = async (config) => {
      const url = `${config.baseURL ?? ''}${config.url ?? ''}`
      urls.push(url)
      if (url.endsWith('/config/emr-templates')) {
        return okEnvelope(config, [])
      }
      throw new Error('Unexpected call in OUTPATIENT consultations: ' + url)
    }

    const page = useConsultations()
    expect(page.category.value).toBe('OUTPATIENT')
    await page.loadLookups()
    expect(urls.some((u) => u.includes('/encounters'))).toBe(false)
    expect(urls.some((u) => u.endsWith('/config/emr-templates'))).toBe(true)
  })
})
