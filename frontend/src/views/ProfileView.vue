<script setup lang="ts">
import AppShell from '@/components/AppShell.vue'
import { formatDurationSeconds, useAssistantProfile } from '@/composables/usePersonalAssistant'

const {
  auth,
  TOOL_LABELS,
  memories,
  audits,
  loading,
  editingIndex,
  editingText,
  roleDisplay,
  startEdit,
  saveEdit,
  removeMemory,
  formatTime,
} = useAssistantProfile()

void formatDurationSeconds
</script>

<template>
  <AppShell title="个人信息">
    <div class="profile-page" v-loading="loading">
      <section class="section-card profile-identity">
        <div class="identity-body">
          <span class="identity-avatar" aria-hidden="true">{{ (auth.username || '未').slice(0, 1) }}</span>
          <div class="identity-main">
            <div class="identity-head">
              <h2>{{ auth.username || '未登录' }}</h2>
              <span class="workspace-pill">{{ auth.isOutpatientWorkspace ? '门诊工作站' : '住院工作站' }}</span>
            </div>
            <p class="identity-roles">角色：{{ roleDisplay }}</p>
          </div>
        </div>
      </section>

      <section class="section-card profile-card">
        <div class="section-title">
          <span>AI 助手长期记忆</span>
          <span class="calm-mono count-badge">{{ memories.length }} 条</span>
        </div>
        <div class="section-body">
          <p class="sub">助手从对话中沉淀的偏好与决定，仅本人可见，可修改或删除。患者隐私信息不会进入记忆。</p>
          <div v-if="memories.length === 0" class="empty">暂无长期记忆。对助手说“记住……”即可添加。</div>
          <div v-for="(entry, index) in memories" :key="index" class="memory-row">
            <template v-if="editingIndex === index">
              <el-input v-model="editingText" type="textarea" :autosize="{ minRows: 1, maxRows: 3 }" />
              <el-button type="primary" size="small" @click="saveEdit(index)">保存</el-button>
              <el-button size="small" @click="editingIndex = -1">取消</el-button>
            </template>
            <template v-else>
              <span class="memory-text">{{ entry }}</span>
              <el-button link type="primary" size="small" @click="startEdit(index)">修改</el-button>
              <el-button link type="danger" size="small" @click="removeMemory(index)">删除</el-button>
            </template>
          </div>
        </div>
      </section>

      <section class="section-card profile-card">
        <div class="section-title">
          <span>AI 工具调用记录</span>
          <span class="calm-mono count-badge">{{ audits.length }} 条</span>
        </div>
        <div class="section-body">
          <p class="sub">最近的助手工具调用，普通用户仅看本人，管理员/质控可看全部。</p>
          <div v-if="audits.length === 0" class="empty">暂无调用记录。</div>
          <div v-for="(item, index) in audits" :key="index" class="audit-row">
            <span class="audit-tool">{{ TOOL_LABELS[item.toolName] || item.toolName || '对话' }}</span>
            <span class="audit-msg">{{ item.message }}</span>
            <span class="audit-meta calm-mono">{{ formatTime(item.startedAt) }}<template v-if="item.durationMs != null"> · {{ formatDurationSeconds(item.durationMs) }}s</template></span>
          </div>
        </div>
      </section>
    </div>
  </AppShell>
</template>

<style scoped>
.profile-page {
  display: flex;
  flex-direction: column;
  gap: 16px;
  max-width: 920px;
  min-width: 0;
}

.identity-body {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 18px 20px;
  background:
    radial-gradient(circle at 4% 20%, var(--accent-light) 0%, transparent 42%),
    var(--surface);
}

.identity-avatar {
  flex: 0 0 auto;
  width: 48px;
  height: 48px;
  display: grid;
  place-items: center;
  border-radius: var(--radius-md);
  background: var(--accent-soft);
  border: 1px solid color-mix(in oklch, var(--accent) 24%, var(--border));
  color: var(--accent);
  font: 700 20px/1 var(--font-display);
}

.identity-main {
  display: grid;
  gap: 4px;
  min-width: 0;
}

.identity-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.identity-head h2 {
  margin: 0;
  font-size: 20px;
  font-weight: 600;
  color: var(--fg);
  line-height: 1.3;
}

.workspace-pill {
  display: inline-flex;
  align-items: center;
  padding: 3px 10px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 11px;
  font-weight: 600;
  line-height: 1.4;
  white-space: nowrap;
}

.identity-roles {
  margin: 0;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.5;
  font-variant-numeric: tabular-nums;
  word-break: break-word;
}

.profile-card .section-title {
  justify-content: space-between;
}

.count-badge {
  display: inline-flex;
  align-items: center;
  padding: 2px 10px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 12px;
  font-weight: 600;
  line-height: 1.4;
  white-space: nowrap;
}

.sub {
  color: var(--muted);
  font-size: 13px;
  line-height: 1.6;
  margin: 0 0 12px;
}

.empty {
  padding: 20px 12px;
  border: 1px dashed var(--border);
  border-radius: var(--radius-md);
  background: var(--surface-subtle, var(--bg));
  color: var(--muted);
  font-size: 13px;
  text-align: center;
}

.memory-row {
  display: flex;
  align-items: flex-start;
  flex-wrap: wrap;
  gap: 8px;
  padding: 10px 12px;
  border-top: 1px solid var(--border);
  border-radius: var(--radius-sm, 6px);
  transition: background-color var(--duration-fast, 140ms) var(--ease-out, ease-out);
}

.memory-row:hover {
  background: var(--accent-light);
}

.memory-row:focus-within {
  background: var(--surface-subtle, var(--bg));
}

.memory-text {
  flex: 1 1 220px;
  min-width: 0;
  font-size: 14px;
  line-height: 1.6;
  color: var(--fg);
  word-break: break-word;
}

.audit-row {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 6px 12px;
  padding: 10px 12px;
  border-top: 1px solid var(--border);
  border-radius: var(--radius-sm, 6px);
  font-size: 13px;
  transition: background-color var(--duration-fast, 140ms) var(--ease-out, ease-out);
}

.audit-row:hover {
  background: var(--accent-light);
}

.audit-tool {
  display: inline-flex;
  align-items: center;
  padding: 2px 9px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 11px;
  font-weight: 600;
  line-height: 1.5;
  white-space: nowrap;
}

.audit-msg {
  flex: 1 1 260px;
  min-width: 0;
  color: var(--fg);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.audit-meta {
  color: var(--muted);
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.profile-page :deep(.el-button:focus-visible),
.profile-page :deep(.el-input__wrapper):focus-within {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}

@media (max-width: 768px) {
  .identity-body {
    padding: 14px;
    align-items: flex-start;
  }

  .identity-avatar {
    width: 40px;
    height: 40px;
    font-size: 17px;
  }

  .profile-card :deep(.section-body) {
    padding: 12px 14px 16px;
  }

  .memory-row,
  .audit-row {
    padding: 10px;
  }

  .audit-msg {
    flex: 1 1 100%;
    white-space: normal;
    word-break: break-word;
  }

  .audit-meta {
    white-space: normal;
  }
}

@media (prefers-reduced-motion: reduce) {
  .memory-row,
  .audit-row {
    transition: none;
  }
}
</style>
