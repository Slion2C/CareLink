<script setup lang="ts">
import { nextTick, onMounted, ref } from 'vue'
import { apiGet, apiPost } from '@/api/client'
import { useAuthStore } from '@/stores/auth'
import { useRouter } from 'vue-router'

interface Turn { role: string; text: string }
interface AssistantAction { type: string; navigateTo: string; label: string; payload: Record<string, string> }
interface ChatReply { reply: string; toolUsed?: string | null; history: Turn[]; sessionId: string; navigateTo?: string | null; action?: AssistantAction | null }
interface SessionInfo { sessionId: string; title: string; turnCount: number }

const auth = useAuthStore()
const router = useRouter()
const open = ref(sessionStorage.getItem('ai-assistant-open') === '1')
const input = ref('')
const loading = ref(false)
const turns = ref<Turn[]>([])
const bodyRef = ref<HTMLElement | null>(null)
const sessions = ref<SessionInfo[]>([])
const sessionId = ref('')
const pendingAction = ref<AssistantAction | null>(null)

onMounted(async () => {
  const savedSession = sessionStorage.getItem('ai-assistant-session') || ''
  if (open.value) {
    await loadSessions()
    if (savedSession) await switchSession(savedSession)
  }
})

async function loadSessions() {
  try {
    sessions.value = await apiGet<SessionInfo[]>('/ai/assistant/sessions')
  } catch { sessions.value = [] }
}

async function switchSession(id: string) {
  sessionId.value = id
  turns.value = []
  if (!id) return
  try {
    const result = await apiGet<ChatReply>(`/ai/assistant/sessions/${id}`)
    turns.value = result.history
    await scrollBottom()
  } catch { /* 切换失败保持空 */ }
}

function newSession() {
  sessionId.value = ''
  turns.value = []
}

function toggleOpen() {
  open.value = !open.value
  sessionStorage.setItem('ai-assistant-open', open.value ? '1' : '0')
  if (open.value) void loadSessions()
}

async function runAction() {
  if (!pendingAction.value) return
  sessionStorage.setItem('ai-pending-prefill', JSON.stringify(pendingAction.value))
  const target = pendingAction.value.navigateTo
  pendingAction.value = null
  await router.push(target)
}

async function scrollBottom() {
  await nextTick()
  if (bodyRef.value) bodyRef.value.scrollTop = bodyRef.value.scrollHeight
}

async function send() {
  const message = input.value.trim()
  if (!message || loading.value) return
  input.value = ''
  turns.value.push({ role: 'user', text: message })
  loading.value = true
  await scrollBottom()
  try {
    const rawWard = auth.wardIds?.[0] || ''
    const wardId = /^\d+$/.test(rawWard) ? rawWard : undefined
    const result = await apiPost<ChatReply>('/ai/assistant/chat', { message, wardId, sessionId: sessionId.value || undefined }, `assistant-${Date.now()}`)
    sessionId.value = result.sessionId
    sessionStorage.setItem('ai-assistant-session', result.sessionId)
    void loadSessions()
    pendingAction.value = result.action ?? null
    if (result.navigateTo) {
      await router.push(result.navigateTo)
    }
    turns.value = result.history.length ? result.history : [...turns.value, { role: 'assistant', text: result.reply }]
  } catch {
    turns.value.push({ role: 'assistant', text: '助手暂时不可用，请稍后重试。' })
  } finally {
    loading.value = false
    await scrollBottom()
  }
}

</script>

<template>
  <button class="ai-fab" type="button" @click="toggleOpen">AI 助手</button>
  <section v-if="open" class="ai-panel">
    <header class="ai-panel__head">
      <strong>AI 助手</strong>
      <span>可问规范、过敏交叉、派工推荐</span>
      <el-select :model-value="sessionId" placeholder="历史会话" size="small" style="width:130px" @change="switchSession">
        <el-option v-for="item in sessions" :key="item.sessionId" :label="item.title" :value="item.sessionId" />
      </el-select>
      <button type="button" @click="newSession">新会话</button>
    </header>
    <div ref="bodyRef" class="ai-panel__body">
      <p v-if="turns.length === 0" class="ai-panel__hint">试试问：青霉素过敏能用头孢吗？ / 新任务派给谁？</p>
      <div v-for="(turn, index) in turns" :key="index" class="ai-msg" :class="turn.role">
        {{ turn.text }}
      </div>
      <div v-if="loading" class="ai-msg assistant">思考中…</div>
      <button v-if="pendingAction" class="ai-action-btn" type="button" @click="runAction">{{ pendingAction.label }}</button>
    </div>
    <footer class="ai-panel__foot">
      <el-input v-model="input" placeholder="输入问题，回车发送" @keyup.enter="send" />
      <el-button type="primary" :loading="loading" @click="send">发送</el-button>
    </footer>
  </section>
</template>

<style scoped>
.ai-fab { position: fixed; right: 24px; bottom: 24px; z-index: 2000; padding: 12px 20px; border: 0; border-radius: 999px; background: linear-gradient(135deg, #14532d, #2e9e5b); color: #fff; font-weight: 600; box-shadow: 0 8px 24px rgb(20 83 45 / 35%); cursor: pointer; }
.ai-panel { position: fixed; right: 24px; bottom: 84px; z-index: 2000; width: min(400px, calc(100vw - 32px)); height: min(560px, calc(100vh - 120px)); display: flex; flex-direction: column; background: #fff; border: 1px solid #dbe4ea; border-radius: 16px; box-shadow: 0 16px 48px rgb(15 23 42 / 18%); overflow: hidden; }
.ai-panel__head { display: flex; align-items: center; gap: 8px; padding: 14px 16px; border-bottom: 1px solid #eef2f5; }
.ai-panel__head span { flex: 1; color: #64748b; font-size: 12px; }
.ai-panel__head button { border: 0; background: none; color: #2e9e5b; cursor: pointer; }
.ai-panel__body { flex: 1; overflow-y: auto; padding: 16px; display: flex; flex-direction: column; gap: 10px; }
.ai-panel__hint { color: #94a3b8; font-size: 13px; }
.ai-msg { max-width: 85%; padding: 10px 12px; border-radius: 12px; font-size: 14px; line-height: 1.6; white-space: pre-wrap; }
.ai-msg.user { align-self: flex-end; background: #dcf2e3; }
.ai-msg.assistant { align-self: flex-start; background: #f1f5f9; }
.ai-action-btn { align-self: flex-start; border: 1px solid #2e9e5b; background: #e8f7ee; color: #14532d; border-radius: 999px; padding: 8px 14px; cursor: pointer; font-size: 13px; }
.ai-action-btn:hover { background: #d3f0dd; }
.ai-panel__foot { display: flex; gap: 8px; padding: 12px; border-top: 1px solid #eef2f5; }
</style>
