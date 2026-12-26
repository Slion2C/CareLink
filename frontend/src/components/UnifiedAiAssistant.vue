<script setup lang="ts">
import { fmtDateTime, labelOf, sanitizeDisplayText } from '@/utils/labels'
import { renderSafeMarkdown } from '@/utils/safeMarkdown'
import { formatDurationSeconds, modelDisplayLabel, usePersonalAssistant } from '@/composables/usePersonalAssistant'

// formatDurationSeconds 由 composable 统一导出，保留引用便于展示耗时统一口径
// 患者下拉刷新竞态保护（patientsLoadSeq）已下沉至 usePersonalAssistant，组件保持零直连 API
void formatDurationSeconds

const {
  auth,
  open,
  expanded,
  input,
  loading,
  turns,
  bodyRef,
  sessions,
  sessionId,
  pendingAction,
  activeProactiveCard,
  patients,
  selectedEncounterId,
  panelRef,
  panelPosition,
  dragging,
  panelStyle,
  isOutpatient,
  selectedPatient,
  filteredSessions,
  sessionOptionLabel,
  sessionOptionSubLabel,
  lastAssistantIndex,
  hasUserTurn,
  patientHint,
  quickPrompts,
  confirming,
  confirmReason,
  sessionError,
  copiedIndex,
  loadPatients,
  onPatientChange,
  onPatientDropdownVisible,
  patientOptionLabel,
  toggleOpen,
  toggleExpanded,
  onDragStart,
  resetPanelPosition,
  newSession,
  switchSession,
  loadSessions,
  send,
  sendPrompt,
  confirmInChat,
  runAction,
  runProactiveAction,
  dismissProactiveCard,
  toggleCot,
  toolLabel,
  argsLabel,
  cotSeconds,
  stepSeconds,
  onInputKeydown,
  stopGeneration,
  copyReply,
  regenerateLast,
  clearSessionError,
  dismissPendingAction,
} = usePersonalAssistant()

// 保留原有 sessions / panelPosition 等绑定解构以兼容既有测试与模板
void sessions
void panelPosition
void loadPatients
void loadSessions
void onPatientChange
void onPatientDropdownVisible
void patientOptionLabel
</script>

<template>
  <button v-if="!open" class="ai-fab" type="button" aria-label="打开 AI 助手" @click="toggleOpen">
    <span class="ai-fab__icon">✦</span>
    <span>AI 助手</span>
    <span class="ai-fab__dot" aria-hidden="true"></span>
  </button>
  <section
    v-if="open"
    ref="panelRef"
    class="ai-panel"
    :class="{ 'is-expanded': expanded, 'is-dragging': dragging }"
    :style="panelStyle"
    role="dialog"
    aria-label="AI 临床助手"
    :aria-modal="false"
  >
    <header class="ai-panel__head" @pointerdown="onDragStart">
      <div class="ai-brand" title="按住标题栏可拖动浮窗，双击还原位置" @dblclick="resetPanelPosition">
        <span class="ai-brand__icon" aria-hidden="true">✚</span>
        <div class="ai-brand__text">
          <strong>AI 临床助手</strong>
          <span>{{ isOutpatient ? '门诊通用问答 · 仅规范检索与门诊导航' : (selectedPatient ? `已选患者：${selectedPatient.patientName || '患者'} · ${selectedPatient.inpatientNo}` : '通用问答 · 可先选择患者') }}</span>
        </div>
      </div>
      <div class="ai-panel__actions">
        <el-select
          :model-value="sessionId"
          placeholder="历史会话"
          size="small"
          class="ai-history-select"
          popper-class="ai-history-popper"
          :no-data-text="selectedEncounterId ? '当前患者暂无历史会话' : '请先选择患者查看对应历史会话'"
          @update:model-value="switchSession"
        >
          <el-option v-for="item in filteredSessions" :key="item.sessionId" :label="sessionOptionLabel(item)" :value="item.sessionId">
            <span class="ai-session-option">
              <span class="ai-session-option__title">{{ sessionOptionLabel(item) }}</span>
              <span class="ai-session-option__sub">{{ sessionOptionSubLabel(item) }}</span>
            </span>
          </el-option>
        </el-select>
        <button class="ai-head-btn ai-head-btn--new" type="button" title="新会话" aria-label="新会话" @click="newSession">
          <span class="ai-head-btn__icon" aria-hidden="true">＋</span>
          <span class="ai-head-btn__text">新会话</span>
        </button>
        <button
          class="ai-head-btn ai-head-btn--icon"
          type="button"
          :title="expanded ? '还原窗口' : '放大窗口'"
          :aria-label="expanded ? '还原窗口' : '放大窗口'"
          @click="toggleExpanded"
        >
          {{ expanded ? '⤡' : '⤢' }}
        </button>
        <button class="ai-head-btn ai-head-btn--close" type="button" title="关闭 AI 助手" aria-label="关闭 AI 助手" @click="toggleOpen">×</button>
      </div>
    </header>
    <div v-if="sessionError" class="ai-session-error" role="alert">
      <span>{{ sessionError }}</span>
      <button type="button" class="ai-session-error__close" aria-label="关闭提示" @click="clearSessionError">×</button>
    </div>
    <div v-if="!isOutpatient" class="ai-patient-bar">
      <span class="ai-patient-label">患者上下文</span>
      <el-select
        :model-value="selectedEncounterId"
        :disabled="loading"
        filterable
        clearable
        placeholder="选择患者（可选）"
        size="small"
        class="ai-patient-select"
        @update:model-value="onPatientChange"
        @change="onPatientChange"
        @visible-change="onPatientDropdownVisible"
      >
        <el-option
          v-if="selectedEncounterId && !selectedPatient"
          label="已选患者（加载中）"
          :value="selectedEncounterId"
          disabled
        />
        <el-option
          v-for="item in patients"
          :key="item.encounterId"
          :label="patientOptionLabel(item)"
          :value="item.encounterId"
        />
      </el-select>
      <span
        v-if="selectedPatient"
        class="ai-patient-chip"
        :title="`${selectedPatient.admissionDiagnosisName || '诊断待补充'} · ${labelOf(selectedPatient.status)}`"
      >
        {{ selectedPatient.patientName || '患者' }} · {{ selectedPatient.inpatientNo }}
      </span>
      <span v-else class="ai-patient-empty">未选择患者</span>
    </div>
    <div ref="bodyRef" class="ai-panel__body">
      <section
        v-if="activeProactiveCard"
        class="ai-proactive-card"
        role="alert"
        aria-label="主动紧急播报卡片"
      >
        <header class="ai-proactive-card__head">
          <div class="ai-proactive-card__title">
            <span class="ai-proactive-card__badge" aria-hidden="true">!</span>
            <strong>{{ activeProactiveCard.title }}</strong>
          </div>
          <button
            type="button"
            class="ai-proactive-card__close"
            aria-label="关闭紧急提醒"
            title="关闭紧急提醒"
            @click="dismissProactiveCard"
          >×</button>
        </header>
        <div
          class="ai-proactive-card__body ai-md"
          v-html="renderSafeMarkdown(sanitizeDisplayText(activeProactiveCard.markdown))"
        ></div>
        <div v-if="activeProactiveCard.actions.length" class="ai-action-group ai-proactive-card__actions">
          <button
            v-for="action in activeProactiveCard.actions"
            :key="action.navigateTo"
            class="ai-action-btn"
            type="button"
            @click="runProactiveAction(action)"
          >
            <span>前往 {{ action.label }}</span>
            <span aria-hidden="true">→</span>
          </button>
        </div>
      </section>
      <div v-if="turns.length === 0 && !loading && !activeProactiveCard" class="ai-welcome">
        <div class="ai-welcome__icon" aria-hidden="true">✦</div>
        <h3>有什么可以帮您？</h3>
        <p>{{ patientHint }}</p>
        <div class="ai-quick-grid">
          <button
            v-for="prompt in quickPrompts"
            :key="prompt"
            class="ai-quick-chip"
            type="button"
            :disabled="loading"
            @click="sendPrompt(prompt)"
          >
            {{ prompt }}
          </button>
        </div>
      </div>
      <div v-for="(turn, index) in turns" :key="index" class="ai-msg-row" :class="turn.role">
        <span class="ai-avatar" aria-hidden="true">{{ turn.role === 'assistant' ? '✦' : (auth.username ? auth.username.slice(0, 1) : '我') }}</span>
        <div class="ai-bubble">
          <div v-if="turn.steps?.length" class="ai-cot">
            <button type="button" class="ai-cot__toggle" @click="toggleCot(turn)">
              <span>工具调用 {{ turn.steps.length }} 步 · {{ cotSeconds(turn) }}s</span>
              <span class="ai-cot__chevron" :class="{ open: turn.cotOpen }">›</span>
            </button>
            <div v-if="turn.cotOpen" class="ai-cot__body">
              <div v-for="(step, si) in turn.steps" :key="si" class="ai-step">
                <span class="ai-step__tool">{{ toolLabel(step.tool) }}</span>
                <span v-if="step.argsSummary" class="ai-step__args">（{{ argsLabel(step.argsSummary) }}）</span>
                <span class="ai-step__time">{{ stepSeconds(step) }}s</span>
                <div class="ai-step__result">{{ sanitizeDisplayText(step.resultSummary) }}</div>
              </div>
            </div>
          </div>
          <div v-if="turn.role === 'assistant' && turn.modelName" class="ai-model-badge">模型 {{ modelDisplayLabel(turn.modelName) }}</div>
          <template v-if="turn.role === 'assistant'">
            <div v-if="turn.text" class="ai-md" v-html="renderSafeMarkdown(sanitizeDisplayText(turn.text))"></div>
            <div v-if="turn.stopped" class="ai-stopped-tag">已停止生成</div>
            <span v-if="!turn.text && loading && index === turns.length - 1" class="ai-thinking">正在处理<span class="ai-dots" aria-hidden="true"><i></i><i></i><i></i></span></span>
          </template>
          <span v-else-if="turn.text">{{ turn.text }}</span>
          <div v-if="turn.createdAt" class="ai-msg-time">{{ fmtDateTime(turn.createdAt) }}</div>
          <div
            v-if="turn.role === 'assistant' && (turn.text || turn.stopped) && !(loading && index === turns.length - 1)"
            class="ai-bubble-actions"
          >
            <button
              v-if="!(loading && index === turns.length - 1)"
              type="button"
              class="ai-bubble-act"
              @click="copyReply(turn.text, index)"
            >
              {{ copiedIndex === index ? '已复制' : '复制' }}
            </button>
            <button
              v-if="!loading && hasUserTurn && index === lastAssistantIndex"
              type="button"
              class="ai-bubble-act"
              @click="regenerateLast"
            >
              重新生成
            </button>
          </div>
        </div>
      </div>
      <div v-if="loading && !turns.length" class="ai-msg-row assistant">
        <span class="ai-avatar" aria-hidden="true">✦</span>
        <div class="ai-bubble ai-bubble--loading">
          <span>正在处理</span>
          <span class="ai-dots" aria-hidden="true"><i></i><i></i><i></i></span>
        </div>
      </div>
      <div v-if="pendingAction?.confirmToken" class="ai-confirm-card">
        <template v-if="pendingAction.payload.form === 'emr-draft'">
          <div class="ai-draft-head">
            <strong class="ai-draft-title">{{ pendingAction.payload.title || '病历草稿' }}</strong>
            <span class="ai-draft-type">类型：{{ labelOf(pendingAction.payload.recordType || 'DAILY_COURSE') }}</span>
          </div>
          <div class="ai-confirm-card__summary">{{ sanitizeDisplayText(pendingAction.confirmSummary) }}</div>
          <el-input
            v-model="confirmReason"
            type="textarea"
            :rows="4"
            placeholder="请核对或编辑病历草稿内容..."
          />
          <div class="ai-draft-badge">将创建为草稿 DRAFT，不会自动签名</div>
        </template>
        <template v-else>
          <div class="ai-confirm-card__summary">{{ sanitizeDisplayText(pendingAction.confirmSummary) }}</div>
          <el-input v-if="pendingAction.payload.form === 'qc-return'" v-model="confirmReason"
            size="small" placeholder="退回原因（可修改，留空用上方原因）" />
        </template>
        <div class="ai-confirm-card__actions">
          <el-button type="primary" size="small" :loading="confirming" @click="confirmInChat">
            {{ pendingAction.payload.form === 'emr-draft' ? '确认写入病历草稿' : '确认执行' }}
          </el-button>
          <el-button size="small" @click="runAction">{{ pendingAction.label }}</el-button>
          <el-button size="small" link @click="dismissPendingAction">取消</el-button>
        </div>
      </div>
      <div v-else-if="pendingAction" class="ai-action-group">
        <button class="ai-action-btn" type="button" @click="runAction()">
          <span>前往 {{ pendingAction.label }}</span>
          <span aria-hidden="true">→</span>
        </button>
      </div>
    </div>
    <footer class="ai-panel__foot">
      <div class="ai-composer">
        <el-input
          v-model="input"
          type="textarea"
          :autosize="{ minRows: 1, maxRows: 4 }"
          resize="none"
          :placeholder="isOutpatient ? '输入问题，例如：查青霉素与头孢交叉过敏规范…' : '输入问题，例如：这个患者住在哪个床位…'"
          @keydown="onInputKeydown"
        />
        <el-button
          v-if="loading"
          class="ai-send-btn ai-send-btn--stop"
          type="danger"
          plain
          @click="stopGeneration"
        >
          停止生成
        </el-button>
        <el-button
          v-else
          class="ai-send-btn"
          type="primary"
          :disabled="!input.trim()"
          @click="send"
        >
          发送
        </el-button>
      </div>
      <div class="ai-foot-hint">
        <span>Enter 发送 · Shift+Enter 换行</span>
        <span>回答仅基于已授权脱敏数据，需医生确认</span>
      </div>
    </footer>
  </section>
</template>

<style scoped>
.ai-fab {
  position: fixed;
  right: 24px;
  bottom: 24px;
  z-index: 2000;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 12px 20px;
  border: 1px solid color-mix(in oklch, var(--surface) 28%, transparent);
  border-radius: 999px;
  background: var(--accent);
  color: var(--surface);
  font-size: 14px;
  font-weight: 600;
  box-shadow: var(--shadow-lg);
  cursor: pointer;
  transition:
    transform var(--duration-fast, 140ms) var(--ease-out, ease-out),
    box-shadow var(--duration-fast, 140ms) var(--ease-out, ease-out),
    background-color var(--duration-fast, 140ms) var(--ease-out, ease-out);
}
.ai-fab:hover {
  background: var(--accent-hover);
  transform: translateY(-2px);
  box-shadow: var(--shadow-lg);
}
.ai-fab:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}
.ai-fab__icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  border-radius: 50%;
  background: color-mix(in oklch, var(--surface) 18%, transparent);
  font-size: 13px;
}
.ai-fab__dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: color-mix(in oklch, var(--surface) 82%, var(--accent));
  box-shadow: 0 0 0 3px color-mix(in oklch, var(--surface) 26%, transparent);
}
.ai-panel {
  position: fixed;
  right: 24px;
  bottom: 24px;
  z-index: 2000;
  width: min(520px, calc(100vw - 32px));
  height: min(760px, calc(100vh - 104px));
  height: min(760px, calc(100dvh - 104px));
  display: flex;
  flex-direction: column;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-xl);
  box-shadow: var(--shadow-lg);
  overflow: hidden;
  transition:
    width var(--duration-base, 220ms) var(--ease-out, ease-out),
    height var(--duration-base, 220ms) var(--ease-out, ease-out),
    border-radius var(--duration-base, 220ms) var(--ease-out, ease-out);
}
.ai-panel.is-expanded {
  width: min(1040px, calc(100vw - 48px));
  height: calc(100vh - 48px);
  height: calc(100dvh - 48px);
  right: 24px;
  bottom: 24px;
}
.ai-panel__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  min-width: 0;
  padding: 14px 18px;
  border-bottom: 1px solid var(--border);
  background: linear-gradient(180deg, var(--surface) 0%, var(--surface-subtle) 100%);
  cursor: grab;
  touch-action: none;
}
.ai-panel.is-dragging {
  user-select: none;
}
.ai-panel.is-dragging .ai-panel__head {
  cursor: grabbing;
}
.ai-panel.is-dragging .ai-panel__body {
  user-select: none;
}
.ai-panel__head .ai-history-select,
.ai-panel__head button {
  cursor: pointer;
}
.ai-brand {
  display: flex;
  align-items: center;
  gap: 10px;
  flex: 1 1 auto;
  min-width: 0;
}
.ai-brand__icon {
  flex-shrink: 0;
  width: 36px;
  height: 36px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: var(--radius-md);
  background: var(--accent);
  color: var(--surface);
  font-size: 17px;
  box-shadow: var(--shadow-sm);
}
.ai-brand__text {
  display: flex;
  flex-direction: column;
  min-width: 0;
  gap: 2px;
}
.ai-brand__text strong {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--fg);
  font-size: 15px;
  line-height: 1.25;
}
.ai-brand__text span {
  display: block;
  max-width: 230px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--muted);
  font-size: 12px;
}
.ai-panel__actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
  min-width: 0;
}
.ai-history-select {
  flex-shrink: 0;
  width: 168px;
}
.ai-session-option {
  display: flex;
  flex-direction: column;
  line-height: 1.35;
  padding: 2px 0;
}
.ai-session-option__title {
  font-size: 13px;
}
.ai-session-option__sub {
  font-size: 11px;
  opacity: 0.62;
}
.ai-head-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 28px;
  padding: 0 9px;
  border: 1px solid transparent;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--accent);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition:
    background-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    color var(--duration-fast, 140ms) var(--ease-out, ease-out);
}
.ai-head-btn:hover {
  background: var(--accent-soft);
  color: var(--accent-hover);
}
.ai-head-btn:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}
.ai-head-btn--new {
  gap: 3px;
  white-space: nowrap;
}
.ai-head-btn__icon {
  display: none;
  font-size: 15px;
  line-height: 1;
}
.ai-head-btn--icon {
  width: 28px;
  padding: 0;
  font-size: 16px;
  color: var(--muted);
}
.ai-head-btn--close {
  width: 28px;
  padding: 0;
  font-size: 20px;
  line-height: 1;
  color: var(--muted);
}
.ai-head-btn--close:hover {
  background: var(--danger-soft);
  color: var(--danger);
}
.ai-session-error {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 18px;
  border-bottom: 1px solid color-mix(in oklch, var(--danger) 24%, var(--border));
  background: var(--danger-soft);
  color: var(--danger);
  font-size: 12px;
  line-height: 1.5;
}
.ai-session-error__close {
  flex-shrink: 0;
  width: 22px;
  height: 22px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 50%;
  background: transparent;
  color: var(--danger);
  font-size: 16px;
  line-height: 1;
  cursor: pointer;
}
.ai-session-error__close:hover {
  background: color-mix(in oklch, var(--danger) 12%, transparent);
}
.ai-session-error__close:focus-visible {
  outline: 2px solid var(--danger);
  outline-offset: 2px;
}
.ai-patient-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
  padding: 10px 18px;
  border-bottom: 1px solid var(--border);
  background: var(--accent-light);
}
.ai-patient-label {
  flex-shrink: 0;
  color: var(--accent);
  font-size: 12px;
  font-weight: 600;
  white-space: nowrap;
}
.ai-patient-select {
  flex: 1;
  min-width: 0;
}
.ai-patient-chip {
  flex-shrink: 0;
  max-width: 170px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  padding: 4px 10px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 12px;
  font-weight: 500;
}
.ai-patient-empty {
  flex-shrink: 0;
  color: var(--muted);
  font-size: 12px;
}
.ai-panel__body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 18px;
  display: flex;
  flex-direction: column;
  gap: 14px;
  background: var(--surface-subtle);
  scrollbar-width: thin;
  scrollbar-color: color-mix(in oklch, var(--muted) 32%, transparent) transparent;
}
.ai-panel__body::-webkit-scrollbar {
  width: 6px;
}
.ai-panel__body::-webkit-scrollbar-thumb {
  border-radius: 999px;
  background: color-mix(in oklch, var(--muted) 28%, transparent);
}
.ai-welcome {
  margin: auto;
  width: min(100%, 440px);
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  gap: 10px;
  padding: 18px 6px;
}
.ai-welcome__icon {
  width: 48px;
  height: 48px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: var(--radius-lg);
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 22px;
  box-shadow: inset 0 0 0 1px var(--border);
}
.ai-welcome h3 {
  margin: 0;
  color: var(--fg);
  font-size: 17px;
  font-weight: 650;
}
.ai-welcome p {
  margin: 0;
  color: var(--muted);
  font-size: 13px;
  line-height: 1.6;
}
.ai-quick-grid {
  width: 100%;
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
  margin-top: 6px;
}
.ai-quick-chip {
  padding: 9px 10px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface);
  color: var(--fg);
  font-size: 12px;
  line-height: 1.35;
  cursor: pointer;
  transition:
    border-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    background-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    transform var(--duration-fast, 140ms) var(--ease-out, ease-out);
}
.ai-quick-chip:hover:not(:disabled) {
  border-color: var(--accent);
  background: var(--accent-light);
  transform: translateY(-1px);
}
.ai-quick-chip:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}
.ai-quick-chip:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}
.ai-msg-row {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  max-width: 88%;
}
.ai-msg-row.user {
  align-self: flex-end;
  flex-direction: row-reverse;
}
.ai-msg-row.assistant {
  align-self: flex-start;
}
.ai-avatar {
  flex-shrink: 0;
  width: 26px;
  height: 26px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  font-size: 12px;
  font-weight: 600;
}
.ai-msg-row.assistant .ai-avatar {
  background: var(--accent);
  color: var(--surface);
}
.ai-msg-row.user .ai-avatar {
  background: var(--accent-soft);
  color: var(--accent);
}
.ai-bubble {
  max-width: 82%;
  padding: 10px 13px;
  border-radius: var(--radius-lg);
  font-size: 14px;
  line-height: 1.65;
  white-space: pre-wrap;
  word-break: break-word;
}
.ai-msg-row.assistant .ai-bubble {
  background: var(--surface);
  border: 1px solid var(--border);
  color: var(--fg);
  box-shadow: var(--shadow-sm);
  border-top-left-radius: 4px;
}
.ai-msg-row.user .ai-bubble {
  background: var(--accent-soft);
  border: 1px solid color-mix(in oklch, var(--accent) 24%, var(--border));
  color: var(--fg);
  border-top-right-radius: 4px;
}
.ai-md {
  white-space: normal;
  font-variant-numeric: tabular-nums;
}
.ai-md :deep(p),
.ai-md :deep(ul),
.ai-md :deep(ol) {
  margin: 0 0 6px;
}
.ai-md :deep(p:last-child),
.ai-md :deep(ul:last-child),
.ai-md :deep(ol:last-child) {
  margin-bottom: 0;
}
.ai-md :deep(.md-heading) {
  font-weight: 650;
  color: var(--fg);
  margin: 0 0 6px;
}
.ai-md :deep(.md-list) {
  padding-left: 18px;
}
.ai-md :deep(li) {
  margin: 2px 0;
}
.ai-md :deep(strong) {
  color: var(--fg);
  font-weight: 650;
}
.ai-md :deep(.md-p) {
  margin: 0 0 6px;
}
.ai-md :deep(code) {
  padding: 1px 5px;
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  background: var(--fg-soft);
  color: var(--fg);
  font-family: var(--font-mono);
  font-size: 12px;
}
.ai-stopped-tag {
  display: inline-flex;
  align-items: center;
  margin-top: 6px;
  padding: 1px 8px;
  border: 1px solid var(--border);
  border-radius: 999px;
  background: var(--fg-soft);
  color: var(--muted);
  font-size: 11px;
  line-height: 1.5;
}
.ai-bubble-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-top: 8px;
  padding-top: 6px;
  border-top: 1px dashed var(--border);
}
.ai-bubble-act {
  padding: 1px 8px;
  border: 1px solid transparent;
  border-radius: 999px;
  background: transparent;
  color: var(--muted);
  font-size: 11px;
  line-height: 1.6;
  cursor: pointer;
  transition:
    color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    background-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    border-color var(--duration-fast, 140ms) var(--ease-out, ease-out);
}
.ai-bubble-act:hover {
  border-color: var(--border);
  background: var(--accent-light);
  color: var(--accent);
}
.ai-bubble-act:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}
.ai-msg-time { margin-top: 4px; font-size: 11px; color: var(--muted); font-variant-numeric: tabular-nums; }
.ai-cot { margin-bottom: 8px; }
.ai-model-badge { margin-bottom: 4px; font-size: 11px; color: var(--muted); }
.ai-cot__toggle {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 0;
  border: 0;
  background: none;
  cursor: pointer;
  font-size: 12px;
  color: var(--muted);
  font-variant-numeric: tabular-nums;
}
.ai-cot__toggle:hover { color: var(--fg); }
.ai-cot__toggle:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  border-radius: var(--radius-sm);
}
.ai-cot__chevron { display: inline-block; transition: transform var(--duration-fast, 140ms) var(--ease-out, ease-out); font-size: 14px; line-height: 1; }
.ai-cot__chevron.open { transform: rotate(90deg); }
.ai-cot__body { margin-top: 6px; padding-left: 10px; border-left: 2px solid var(--border); font-size: 12px; color: var(--muted); }
.ai-step { margin-top: 6px; }
.ai-step:first-child { margin-top: 0; }
.ai-step__tool { color: var(--fg); font-weight: 600; }
.ai-step__time { margin-left: 6px; color: var(--muted); font-variant-numeric: tabular-nums; }
.ai-step__result { margin-top: 2px; line-height: 1.5; }
.ai-bubble--loading {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  color: var(--muted);
}
.ai-dots {
  display: inline-flex;
  gap: 3px;
  align-items: center;
}
.ai-dots i {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--accent);
  animation: ai-dot-bounce 1.1s infinite ease-in-out;
}
.ai-dots i:nth-child(2) { animation-delay: 0.15s; }
.ai-dots i:nth-child(3) { animation-delay: 0.3s; }
@keyframes ai-dot-bounce {
  0%, 80%, 100% { transform: translateY(0); opacity: 0.45; }
  40% { transform: translateY(-4px); opacity: 1; }
}
.ai-proactive-card {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 14px 16px;
  border: 1px solid color-mix(in oklch, var(--danger) 35%, var(--border));
  border-radius: 16px;
  background: color-mix(in oklch, var(--danger) 4%, var(--surface));
  box-shadow: 0 8px 24px rgb(15 23 42 / 8%);
  transition:
    border-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    background-color var(--duration-fast, 140ms) var(--ease-out, ease-out);
}
.ai-proactive-card__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
}
.ai-proactive-card__title {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  color: var(--danger);
  font-size: 14px;
  line-height: 1.4;
}
.ai-proactive-card__badge {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  border-radius: 50%;
  background: var(--danger);
  color: var(--surface);
  font-size: 12px;
  font-weight: 700;
}
.ai-proactive-card__close {
  flex-shrink: 0;
  padding: 0 2px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--muted);
  font-size: 18px;
  line-height: 1;
  cursor: pointer;
  transition:
    color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    background-color var(--duration-fast, 140ms) var(--ease-out, ease-out);
}
.ai-proactive-card__close:hover {
  color: var(--danger);
  background: color-mix(in oklch, var(--danger) 10%, transparent);
}
.ai-proactive-card__close:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}
.ai-proactive-card__body {
  font-size: 13px;
  line-height: 1.65;
  color: var(--fg);
  word-break: break-word;
}
.ai-proactive-card__actions {
  align-self: stretch;
}
.ai-proactive-card .ai-action-btn {
  border-color: color-mix(in oklch, var(--danger) 45%, var(--accent));
  background: color-mix(in oklch, var(--danger) 6%, var(--surface));
}
.ai-action-group {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-self: flex-start;
}
.ai-action-btn {
  align-self: flex-start;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  border: 1px solid var(--accent);
  background: var(--accent-soft);
  color: var(--accent);
  border-radius: 999px;
  padding: 8px 16px;
  cursor: pointer;
  font-size: 13px;
  font-weight: 500;
  transition:
    background-color var(--duration-fast, 140ms) var(--ease-out, ease-out),
    transform var(--duration-fast, 140ms) var(--ease-out, ease-out);
}
.ai-action-btn:hover {
  background: var(--accent-light);
  transform: translateY(-1px);
}
.ai-action-btn:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}
@media (prefers-reduced-motion: reduce) {
  .ai-proactive-card,
  .ai-proactive-card__close {
    transition: none;
    animation: none;
  }
}
.ai-panel__foot {
  padding: 12px 16px 10px;
  border-top: 1px solid var(--border);
  background: var(--surface);
}
.ai-composer {
  display: flex;
  align-items: flex-end;
  gap: 8px;
  min-width: 0;
}
.ai-composer :deep(.el-textarea) {
  flex: 1;
  min-width: 0;
}
.ai-composer :deep(.el-textarea__inner) {
  border-radius: var(--radius-md);
  resize: none;
  padding: 9px 12px;
  line-height: 1.5;
  box-shadow: 0 0 0 1px var(--border) inset;
  background: var(--surface);
  color: var(--fg);
}
.ai-composer :deep(.el-textarea__inner:focus) {
  box-shadow: 0 0 0 1px var(--accent) inset, var(--focus-ring);
}
.ai-send-btn {
  flex-shrink: 0;
  min-width: 76px;
  border-radius: var(--radius-md);
  --el-button-bg-color: var(--accent);
  --el-button-border-color: var(--accent);
  --el-button-hover-bg-color: var(--accent-hover);
  --el-button-hover-border-color: var(--accent-hover);
}
.ai-send-btn:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}
.ai-send-btn--stop {
  --el-button-bg-color: var(--danger-soft);
  --el-button-border-color: color-mix(in oklch, var(--danger) 40%, var(--border));
  --el-button-text-color: var(--danger);
  --el-button-hover-bg-color: var(--danger-soft);
  --el-button-hover-border-color: var(--danger);
  --el-button-hover-text-color: var(--danger);
}
.ai-foot-hint {
  display: flex;
  justify-content: space-between;
  gap: 10px;
  margin-top: 8px;
  color: var(--muted);
  font-size: 11px;
  line-height: 1.4;
  font-variant-numeric: tabular-nums;
}
.ai-confirm-card {
  margin: 8px 12px;
  padding: 12px;
  border: 1px solid color-mix(in oklch, var(--accent) 24%, var(--border));
  background: var(--accent-light);
  border-radius: var(--radius-md);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.ai-confirm-card__summary { font-size: 13px; color: var(--fg); line-height: 1.6; }
.ai-draft-head {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  justify-content: space-between;
  gap: 6px 10px;
}
.ai-draft-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--fg);
}
.ai-draft-type {
  color: var(--muted);
  font-size: 11px;
  font-family: var(--font-mono);
  font-variant-numeric: tabular-nums;
}
.ai-draft-badge {
  display: inline-flex;
  align-items: center;
  width: fit-content;
  padding: 2px 9px;
  border: 1px solid color-mix(in oklch, var(--warning) 32%, var(--border));
  border-radius: 999px;
  background: var(--warning-soft);
  color: var(--warning);
  font-size: 11px;
  font-weight: 600;
  line-height: 1.5;
}
.ai-confirm-card__actions { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
.ai-confirm-card__actions :deep(.el-button:focus-visible) {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  box-shadow: var(--focus-ring);
}
@media (max-width: 720px) {
  .ai-fab {
    right: 16px;
    bottom: 16px;
  }
  .ai-panel,
  .ai-panel.is-expanded {
    inset: 8px;
    left: 8px !important;
    top: 8px !important;
    right: 8px !important;
    bottom: 8px !important;
    width: calc(100vw - 16px);
    height: calc(100vh - 16px);
    height: calc(100dvh - 16px);
    border-radius: var(--radius-lg);
  }
  .ai-panel__head {
    flex-wrap: wrap;
    align-items: flex-start;
    padding: 12px;
    gap: 8px;
  }
  .ai-brand {
    flex: 1 1 100%;
  }
  .ai-brand__text {
    flex: 1;
  }
  .ai-brand__text strong,
  .ai-brand__text span {
    max-width: 100%;
  }
  .ai-panel__actions {
    width: 100%;
    flex-wrap: wrap;
    justify-content: flex-end;
    gap: 4px;
  }
  .ai-patient-bar {
    padding: 8px 12px;
    flex-wrap: wrap;
  }
  .ai-panel__body {
    padding: 14px;
  }
  .ai-quick-grid {
    grid-template-columns: 1fr;
  }
  .ai-foot-hint {
    flex-direction: column;
    gap: 2px;
  }
}
@media (max-width: 480px) {
  .ai-panel__head {
    padding: 10px 12px;
    gap: 8px;
  }
  .ai-brand__icon {
    width: 32px;
    height: 32px;
    border-radius: var(--radius-md);
    font-size: 15px;
  }
  .ai-panel__actions {
    gap: 3px;
  }
  .ai-history-select {
    flex: 1 1 auto;
    width: auto;
    min-width: 0;
  }
  .ai-head-btn--new,
  .ai-head-btn--icon,
  .ai-head-btn--close {
    flex-shrink: 0;
    width: 32px;
    height: 32px;
    padding: 0;
  }
  .ai-head-btn--new .ai-head-btn__icon {
    display: inline;
  }
  .ai-head-btn--new .ai-head-btn__text {
    display: none;
  }
  .ai-patient-bar {
    padding: 8px 12px;
    gap: 6px;
  }
  .ai-patient-label {
    display: none;
  }
  .ai-patient-chip {
    max-width: 112px;
    padding: 3px 8px;
    font-size: 11px;
  }
  .ai-patient-empty {
    display: none;
  }
  .ai-panel__foot {
    padding: 10px 12px 8px;
  }
  .ai-send-btn {
    min-width: 64px;
    padding-left: 10px;
    padding-right: 10px;
  }
  .ai-foot-hint {
    font-size: 10px;
  }
}
@media (prefers-reduced-motion: reduce) {
  .ai-fab,
  .ai-panel,
  .ai-head-btn,
  .ai-quick-chip,
  .ai-bubble-act,
  .ai-cot__chevron,
  .ai-action-btn {
    transition: none;
  }
  .ai-fab:hover,
  .ai-quick-chip:hover:not(:disabled),
  .ai-action-btn:hover {
    transform: none;
  }
  .ai-dots i {
    animation: none;
  }
}
</style>

<style>
.ai-history-popper .el-select-dropdown__item {
  height: auto;
  min-height: 40px;
  padding-top: 4px;
  padding-bottom: 4px;
}
</style>
