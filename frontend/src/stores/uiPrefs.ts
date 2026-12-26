import { ref } from 'vue'
import { defineStore } from 'pinia'

export const SIDEBAR_COLLAPSED_STORAGE_KEY = 'carelink-sidebar-collapsed'

function readSidebarCollapsed(): boolean {
  try {
    if (typeof localStorage === 'undefined') {
      return false
    }
    return localStorage.getItem(SIDEBAR_COLLAPSED_STORAGE_KEY) === '1'
  } catch {
    return false
  }
}

function writeSidebarCollapsed(value: boolean): void {
  try {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(SIDEBAR_COLLAPSED_STORAGE_KEY, value ? '1' : '0')
    }
  } catch {
    // 配额/隐私模式下仅内存生效
  }
}

export const useUiPrefsStore = defineStore('uiPrefs', () => {
  const sidebarCollapsed = ref(readSidebarCollapsed())

  function setSidebarCollapsed(value: boolean): void {
    sidebarCollapsed.value = value
    writeSidebarCollapsed(value)
  }

  function toggleSidebar(): void {
    setSidebarCollapsed(!sidebarCollapsed.value)
  }

  function refreshFromStorage(): void {
    sidebarCollapsed.value = readSidebarCollapsed()
  }

  return {
    sidebarCollapsed,
    setSidebarCollapsed,
    toggleSidebar,
    refreshFromStorage,
  }
})
