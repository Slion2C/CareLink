import { computed, ref } from 'vue'
import { getAuthMode, loginWithPassword, type AuthMode, type RealLoginSession } from '../api/auth'
import { ApiError } from '../api/client'
import type { WorkstationMode } from '../types/api'
import { toUserErrorMessage } from '../utils/userErrorMessage'
import { validUnifiedLoginUrl } from './useAuthCallback'

export type { AuthMode, RealLoginSession } from '../api/auth'

/** 登录页展示形态：确认中 / 演示选岗位（仅本地）/ 前往统一登录（joint）/ 真实账号登录（未配统一入口时回退）/ 均不可用。 */
export type LoginDisplay = 'loading' | 'demo' | 'unified' | 'real' | 'unavailable'

/**
 * 由服务端登录方式决定展示形态（纯函数，便于单测）：
 * 演示开启（本地）保留选岗位；joint 真实登录开启且已配置统一登录入口时
 * 降级为「前往统一登录」跳转；未配置统一入口时回退账号密码表单；两者都关则不可用。
 */
export function resolveLoginDisplay(mode: AuthMode | null): LoginDisplay {
  if (!mode) {
    return 'loading'
  }
  if (mode.demoAuthEnabled) {
    return 'demo'
  }
  if (mode.realLoginEnabled) {
    return validUnifiedLoginUrl(mode.unifiedLoginUrl) ? 'unified' : 'real'
  }
  return 'unavailable'
}

export function useRealAuth() {
  const mode = ref<AuthMode | null>(null)
  const modeLoading = ref(false)
  const modeErrorMessage = ref('')
  const loginLoading = ref(false)
  const errorMessage = ref('')

  /**
   * mode 请求失败时回退演示选岗位显示（不白屏），并给出中文提示；
   * 若实际为联合环境，演示登录会被服务端拒绝，用户可按提示刷新或联系管理员。
   */
  const display = computed<LoginDisplay>(() => {
    if (!mode.value && modeErrorMessage.value) {
      return 'demo'
    }
    return resolveLoginDisplay(mode.value)
  })

  async function loadMode(): Promise<AuthMode | null> {
    modeLoading.value = true
    modeErrorMessage.value = ''
    try {
      mode.value = await getAuthMode()
      return mode.value
    } catch {
      mode.value = null
      modeErrorMessage.value = '登录方式确认失败，已暂时按选择岗位方式显示；如无法登录，请刷新页面或联系管理员。'
      return null
    } finally {
      modeLoading.value = false
    }
  }

  async function login(
    username: string,
    password: string,
    workstation: WorkstationMode,
  ): Promise<RealLoginSession> {
    const account = username.trim()
    if (!account || !password) {
      errorMessage.value = !account ? '请输入账号' : '请输入密码'
      throw new Error(errorMessage.value)
    }
    loginLoading.value = true
    errorMessage.value = ''
    try {
      return await loginWithPassword(account, password, workstation)
    } catch (error) {
      errorMessage.value = loginErrorMessage(error)
      throw error
    } finally {
      loginLoading.value = false
    }
  }

  /** 已校验的统一登录入口地址（http/https 绝对地址），未配置/非法为 null。 */
  const unifiedLoginUrl = computed(() => validUnifiedLoginUrl(mode.value?.unifiedLoginUrl))

  /** 整页跳转统一登录入口；地址非法时不跳转，返回 false 供页面提示。 */
  function goUnifiedLogin(): boolean {
    const url = unifiedLoginUrl.value
    if (!url || typeof window === 'undefined') {
      return false
    }
    window.location.assign(url)
    return true
  }

  return {
    mode, modeLoading, modeErrorMessage, display, loginLoading, errorMessage,
    loadMode, login, unifiedLoginUrl, goUnifiedLogin,
  }
}

function loginErrorMessage(error: unknown): string {
  const message = toUserErrorMessage(error, '登录失败，请稍后重试')
  // 未登录类泛化提示在登录页的真实含义多为账号/密码不正确或无权进入该工作站，避免误导为会话失效；
  // 服务端已给出具体账号/密码提示时保留原文。
  const genericUnauthorized = message === '登录状态已失效，请重新登录' || message === '未登录或登录已失效'
  if (genericUnauthorized || (error instanceof ApiError && error.code === 50002 && !/账号|密码/.test(message))) {
    return '账号或密码不正确，或该账号无权进入此工作站，请核对后重试'
  }
  return message
}
