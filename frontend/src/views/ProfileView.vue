<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppShell from '@/components/AppShell.vue'
import { apiGet, apiPost } from '@/api/client'
import { formatDurationSeconds } from '@/api/ai'
import { useAuthStore } from '@/stores/auth'

interface AuditEntry {
  userId: string
  toolName: string
  message: string
  reply: string
  status: string
  durationMs: number | null
  startedAt: string
}

const auth = useAuthStore()
const memories = ref<string[]>([])
const audits = ref<AuditEntry[]>([])
const loading = ref(false)
const editingIndex = ref(-1)
const editingText = ref('')

const TOOL_LABELS: Record<string, string> = {
  navigate: '跳转页面', patient_info: '查询患者信息', patient_emr: '读取病历摘要',
  patient_orders: '查询有效医嘱', patient_diagnostics: '查询检验检查', patient_charges: '查询费用',
  search_rag_knowledge: '检索知识库', nurse_assignment_recommendation: '派工推荐',
  prefill_admission: '预填入院申请', prefill_orders: '预填医嘱',
  prefill_discharge: '出院定位', prefill_qc_return: '预填质控退回',
  'confirm_nurse-assign': '确认派工指派', 'confirm_qc-return': '确认质控退回',
  model_chat: '模型对话',
}

async function reload() {
  loading.value = true
  const [memoryResult, auditResult] = await Promise.allSettled([
    apiGet<string[]>('/ai/assistant/memory'),
    apiGet<AuditEntry[]>('/ai/assistant/audit?limit=30'),
  ])
  if (memoryResult.status === 'fulfilled') memories.value = memoryResult.value
  else ElMessage.error('记忆加载失败')
  if (auditResult.status === 'fulfilled') audits.value = auditResult.value
  else ElMessage.error('审计记录加载失败')
  {
    loading.value = false
  }
}

function startEdit(index: number) {
  editingIndex.value = index
  editingText.value = memories.value[index]
}

async function saveEdit(index: number) {
  const oldEntry = memories.value[index]
  const newEntry = editingText.value.trim()
  if (!newEntry || newEntry === oldEntry) {
    editingIndex.value = -1
    return
  }
  try {
    const ok = await apiPost<boolean>('/ai/assistant/memory/update', { oldEntry, newEntry })
    if (!ok) { ElMessage.warning('该记忆已被修改，正在刷新'); await reload(); return }
    memories.value[index] = newEntry
    editingIndex.value = -1
    ElMessage.success('记忆已更新')
  } catch {
    ElMessage.error('更新失败')
  }
}

async function removeMemory(index: number) {
  const entry = memories.value[index]
  try {
    await ElMessageBox.confirm('删除后助手将不再使用这条记忆，确认删除？', '删除记忆', { type: 'warning' })
  } catch {
    return
  }
  try {
    const ok = await apiPost<boolean>('/ai/assistant/memory/delete', { oldEntry: entry })
    if (!ok) { ElMessage.warning('该记忆不存在，正在刷新'); await reload(); return }
    memories.value.splice(index, 1)
    ElMessage.success('记忆已删除')
  } catch {
    ElMessage.error('删除失败')
  }
}

function formatTime(value?: string) {
  if (!value) return ''
  const date = new Date(value.endsWith('Z') || value.includes('+') ? value : `${value}Z`)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString('zh-CN', { hour12: false })
}

onMounted(reload)
</script>

<template>
  <AppShell title="个人信息">
    <div class="profile-page" v-loading="loading">
      <section class="card">
        <h2>{{ auth.username || '未登录' }}</h2>
        <p class="sub">{{ auth.isOutpatientWorkspace ? '门诊工作站' : '住院工作站' }}</p>
      </section>

      <section class="card">
        <h3>AI 助手长期记忆</h3>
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
      </section>

      <section class="card">
        <h3>AI 工具调用记录</h3>
        <p class="sub">最近的助手工具调用，普通用户仅看本人，管理员/质控可看全部。</p>
        <div v-if="audits.length === 0" class="empty">暂无调用记录。</div>
        <div v-for="(item, index) in audits" :key="index" class="audit-row">
          <span class="audit-tool">{{ TOOL_LABELS[item.toolName] || item.toolName || '对话' }}</span>
          <span class="audit-msg">{{ item.message }}</span>
          <span class="audit-meta">{{ formatTime(item.startedAt) }}<template v-if="item.durationMs != null"> · {{ formatDurationSeconds(item.durationMs) }}s</template></span>
        </div>
      </section>
    </div>
  </AppShell>
</template>

<style scoped>
.profile-page { display: flex; flex-direction: column; gap: 16px; max-width: 880px; }
.card { background: #fff; border: 1px solid #e2e8f0; border-radius: 12px; padding: 20px; }
.card h2 { margin: 0; font-size: 20px; }
.card h3 { margin: 0 0 4px; font-size: 16px; }
.sub { color: #64748b; font-size: 13px; margin: 4px 0 12px; }
.empty { color: #94a3b8; font-size: 13px; padding: 12px 0; }
.memory-row { display: flex; align-items: flex-start; gap: 8px; padding: 10px 0; border-top: 1px solid #f1f5f9; }
.memory-text { flex: 1; font-size: 14px; line-height: 1.6; }
.audit-row { display: flex; gap: 12px; align-items: baseline; padding: 8px 0; border-top: 1px solid #f1f5f9; font-size: 13px; }
.audit-tool { color: #4f46e5; font-weight: 600; white-space: nowrap; }
.audit-msg { flex: 1; color: #334155; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.audit-meta { color: #94a3b8; white-space: nowrap; }
</style>
