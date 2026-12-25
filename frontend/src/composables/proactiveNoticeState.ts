import { ref } from 'vue'
import type { AssistantAction } from '../api/assistant'

/**
 * 主动紧急播报的零业务依赖共享状态模块：
 * 仅依赖 vue 与纯类型 AssistantAction，可被 stores/auth.ts 安全引用，
 * 避免 auth.ts ↔ proactiveUrgentBriefing.ts 循环依赖。
 */
export type ProactiveRoleKind =
  | 'CHIEF'
  | 'ATTENDING'
  | 'RESIDENT'
  | 'HEAD_NURSE'
  | 'NURSE'
  | 'QC_OFFICER'
  | null

export interface ProactiveNoticePayload {
  userId: string
  roleKind: Exclude<ProactiveRoleKind, null>
  fingerprint: string
  title: string
  markdown: string
  actions: AssistantAction[]
}

export interface ActiveProactiveBriefing {
  userId: string
  roleKind: Exclude<ProactiveRoleKind, null>
  fingerprint: string
  title: string
  markdown: string
  actions: AssistantAction[]
}

/** 模块级内存去重：仅在同一次登录/SPA 运行期生效，退出登录或重新登录时清空。 */
const seenFingerprints = new Map<string, string>()

export function hasSeenProactiveNotice(userId: string | null | undefined, fingerprint: string): boolean {
  if (!userId || !fingerprint) return false
  return seenFingerprints.get(userId) === fingerprint
}

export function markProactiveNoticeSeen(userId: string | null | undefined, fingerprint: string): void {
  if (!userId || !fingerprint) return
  seenFingerprints.set(userId, fingerprint)
}

/** 清空去重状态（供退出/重新登录清理与单元测试 beforeEach 隔离）。 */
export function resetProactiveNoticeSeen(): void {
  seenFingerprints.clear()
}

/** 仅清除指定用户的已读指纹（采集确认无紧急项自动消卡后调用，避免同指纹后续永久被抑制）。 */
export function clearProactiveNoticeSeenForUser(userId: string | null | undefined): void {
  if (!userId) return
  seenFingerprints.delete(userId)
}

/** 跨路由共享的主动紧急播报卡片状态：各页面挂载的 UnifiedAiAssistant 共享同一份，路由切换不丢失。 */
const activeProactiveBriefing = ref<ActiveProactiveBriefing | null>(null)

export function useActiveProactiveBriefing() {
  return activeProactiveBriefing
}

export function setActiveProactiveBriefing(payload: ProactiveNoticePayload): void {
  activeProactiveBriefing.value = {
    userId: payload.userId,
    roleKind: payload.roleKind,
    fingerprint: payload.fingerprint,
    title: payload.title,
    markdown: payload.markdown,
    actions: [...(payload.actions ?? [])],
  }
}

/** 仅消费被点击的那 1 个入口；剩余未处理入口继续保留，全部处理完自动清空卡片。 */
export function consumeProactiveAction(navigateTo: string): void {
  const current = activeProactiveBriefing.value
  if (!current) return
  const index = current.actions.findIndex((action) => action.navigateTo === navigateTo)
  if (index < 0) return
  const remaining = current.actions.filter((_, idx) => idx !== index)
  if (remaining.length === 0) {
    activeProactiveBriefing.value = null
  } else {
    activeProactiveBriefing.value = { ...current, actions: remaining }
  }
}

export function clearActiveProactiveBriefing(): void {
  activeProactiveBriefing.value = null
}

/** 仅清空指定用户的旧卡片；其他用户卡片不受影响。 */
export function clearActiveProactiveBriefingForUser(userId: string | null | undefined): void {
  const current = activeProactiveBriefing.value
  if (!current) return
  if (current.userId === userId) {
    activeProactiveBriefing.value = null
  }
}

/** 退出登录 / 重新登录 / 切换角色时的统一缓存清理：去重指纹 + 旧卡片。 */
export function resetAllProactiveNoticeState(): void {
  resetProactiveNoticeSeen()
  clearActiveProactiveBriefing()
}
