<script setup lang="ts">
import { fmtDateTime, labelOf, sanitizeDisplayText } from '@/utils/labels'
import { renderSafeMarkdown } from '@/utils/safeMarkdown'
import { formatDurationSeconds, modelDisplayLabel, usePersonalAssistant } from '@/composables/usePersonalAssistant'
import './UnifiedAiAssistant.styles.scss'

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
  <div class="ai-assistant-root">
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
  </div>
</template>

<style scoped>
.ai-md :deep(p), .ai-md :deep(ul), .ai-md :deep(ol) { margin: 0 0 6px; }
.ai-md :deep(p:last-child), .ai-md :deep(ul:last-child), .ai-md :deep(ol:last-child) { margin-bottom: 0; }
.ai-md :deep(.md-heading) { font-weight: 700; }
.ai-md :deep(.md-p) { margin: 0 0 4px; }
.ai-md :deep(.md-list) { padding-left: 18px; }
.ai-md :deep(code) { font-family: var(--font-mono); }
.ai-md :deep(strong) { font-weight: 700; }
.ai-assistant-root :focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.ai-assistant-root .ai-msg-time { font-variant-numeric: tabular-nums; }
@media (prefers-reduced-motion: reduce) { .ai-assistant-root * { transition-duration: 0.01ms !important; } }
</style>
