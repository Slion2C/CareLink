<template>
  <section
    v-if="summary"
    class="evidence-gate"
    :class="`gate-${summary.gate}`"
    aria-label="AI 证据门控状态"
  >
    <div class="evidence-heading">
      <div class="heading-left">
        <span class="source-pill">{{ summary.evidenceMode === 'RULE' ? '规则校验' : 'AI 辅助生成' }}</span>
        <strong>证据门控</strong>
      </div>
      <span class="gate-pill" :class="`pill-${summary.gate}`">{{ gateLabel }}</span>
    </div>

    <!-- 指标卡片行 -->
    <div class="metric-grid">
      <div class="metric-cell">
        <span class="metric-val mono">{{ summary.validSourceCount }}</span>
        <span class="metric-lbl">可验证来源</span>
      </div>
      <div class="metric-cell">
        <span class="metric-val mono">{{ summary.claimCount }}</span>
        <span class="metric-lbl">临床声明</span>
      </div>
      <div class="metric-cell">
        <span class="metric-val mono" :class="{ 'val-ok': supportPercent === 100 && summary.claimCount > 0 }">
          {{ summary.supportedClaimCount }}
        </span>
        <span class="metric-lbl">已支持</span>
      </div>
    </div>

    <!-- 证据支持率进度条 -->
    <div class="support-bar-wrap">
      <div class="support-bar-head">
        <span>声明证据支持率</span>
        <strong class="mono">{{ supportPercent }}%</strong>
      </div>
      <div class="support-track">
        <div
          class="support-fill"
          :class="`fill-${summary.gate}`"
          :style="{ width: `${supportPercent}%` }"
        ></div>
      </div>
    </div>

    <div v-if="summary.reasonCodes.length" class="reason-box">
      <strong>需处理项：</strong>{{ reasonText }}
    </div>

    <details v-if="summary.claims.length" class="claim-details" :open="summary.gate === 'BLOCKED' || summary.claims.length <= 3">
      <summary>声明级证据溯源（{{ summary.claims.length }} 条）</summary>
      <ol class="claim-list">
        <li v-for="(claim, idx) in summary.claims" :key="`${claim.claimId}-${idx}`" class="claim-item">
          <div class="claim-head">
            <span>{{ claim.claimText }}</span>
            <span class="claim-status" :class="statusClass(claim)">{{ statusLabel(claim) }}</span>
          </div>
          <div class="claim-meta mono">
            <span>{{ claim.claimType }}</span>
            <span>{{ claim.sourceId }}</span>
            <span class="badge badge-neutral" style="padding: 0 6px; font-size: 10.5px">
              版本锁定：{{ claim.ragDocVersion || claim.sourceVersion }}
            </span>
          </div>
        </li>
      </ol>
      <p class="claim-hint">门控仅核验来源与一致性，不替代医生签字确认。</p>
    </details>
    <div v-else class="empty-claims">
      当前文书暂无 AI 生成的声明级证据条目，按规则校验放行。
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import type { EvidenceClaim, EvidenceSummary } from '@/types'

const props = defineProps<{ summary: EvidenceSummary }>()

const gateLabel = computed(() => ({
  READY_FOR_REVIEW: '待医生确认',
  REVIEW_REQUIRED: '需要人工复核',
  BLOCKED: '已阻断签名',
}[props.summary.gate]))

const supportPercent = computed(() => {
  if (!props.summary.claimCount) return props.summary.gate === 'BLOCKED' ? 0 : 100
  return Math.min(100, Math.round((props.summary.supportedClaimCount / props.summary.claimCount) * 100))
})

const reasonText = computed(() =>
  props.summary.reasonCodes
    .map((c) => ({
      MISSING_INFORMATION: '存在必填章节缺失',
      UNSUPPORTED_CLAIM: '存在未被依据支持的结论',
      SOURCE_CONFLICT: '来源信息存在冲突',
    }[c] || c))
    .join('、'),
)

function statusLabel(claim: EvidenceClaim) {
  if (claim.conflictType === 'CONFLICT') return '存在阻断'
  if (claim.supportStatus === 'MISSING') return '缺失依据'
  if (claim.reviewStatus === 'REVIEWED') return '已支持'
  return '待审核'
}

function statusClass(claim: EvidenceClaim) {
  if (claim.conflictType === 'CONFLICT' || claim.supportStatus === 'MISSING') return 'blocked'
  if (claim.reviewStatus === 'REVIEWED') return 'ok'
  return 'review'
}
</script>

<style scoped>
.evidence-gate {
  margin: 0 0 12px;
  padding: 12px 14px;
  border: 1px solid color-mix(in oklch, var(--accent) 26%, var(--border));
  border-radius: 12px;
  background: linear-gradient(180deg, color-mix(in oklch, var(--accent-soft) 55%, var(--surface)) 0%, var(--surface) 78px);
  font-size: 13px;
}
.gate-REVIEW_REQUIRED {
  border-color: color-mix(in oklch, var(--warning) 35%, var(--border));
  background: linear-gradient(180deg, color-mix(in oklch, var(--warning-soft) 50%, var(--surface)) 0%, var(--surface) 78px);
}
.gate-BLOCKED {
  border-color: color-mix(in oklch, var(--danger) 42%, var(--border));
  background: linear-gradient(180deg, color-mix(in oklch, var(--danger-soft) 55%, var(--surface)) 0%, var(--surface) 78px);
}
.evidence-heading { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.heading-left { display: flex; align-items: center; gap: 8px; }
.source-pill {
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--surface);
  border: 1px solid color-mix(in oklch, var(--accent) 30%, var(--border));
  color: var(--accent-text);
  font-size: 11px;
  font-weight: 600;
}
.gate-pill {
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 600;
}
.pill-READY_FOR_REVIEW { color: var(--accent-text); background: var(--accent-soft); }
.pill-REVIEW_REQUIRED { color: var(--warning); background: var(--warning-soft); }
.pill-BLOCKED { color: var(--danger); background: var(--danger-soft); }

.metric-grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 8px;
  margin-top: 10px;
}
.metric-cell {
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 7px 6px;
  text-align: center;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.metric-val { font-size: 17px; font-weight: 700; color: var(--fg); line-height: 1.1; }
.metric-val.val-ok { color: var(--success); }
.metric-lbl { font-size: 11px; color: var(--muted); }

.support-bar-wrap { margin-top: 10px; }
.support-bar-head {
  display: flex;
  justify-content: space-between;
  font-size: 11.5px;
  color: var(--muted);
  margin-bottom: 4px;
}
.support-track {
  height: 7px;
  border-radius: 999px;
  background: color-mix(in oklch, var(--border) 75%, var(--bg));
  overflow: hidden;
}
.support-fill {
  height: 100%;
  border-radius: 999px;
  transition: width 0.25s ease;
  background: var(--accent);
}
.fill-REVIEW_REQUIRED { background: var(--warning); }
.fill-BLOCKED { background: var(--danger); }

.reason-box {
  margin-top: 10px;
  padding: 7px 10px;
  border-radius: 8px;
  background: var(--danger-soft);
  color: var(--danger);
  font-size: 12px;
}
.claim-details { margin-top: 10px; padding-top: 8px; border-top: 1px dashed var(--border); }
.claim-details summary { cursor: pointer; color: var(--accent-text); font-weight: 600; font-size: 12px; }
.claim-list { margin: 8px 0 0; display: grid; gap: 7px; padding: 0; list-style: none; }
.claim-item { padding: 8px 10px; border: 1px solid var(--border); border-radius: 8px; background: var(--surface); }
.claim-head { display: flex; justify-content: space-between; gap: 8px; align-items: flex-start; font-size: 12px; line-height: 1.45; }
.claim-status { flex-shrink: 0; font-size: 11px; border-radius: 999px; padding: 1px 7px; font-weight: 600; }
.claim-status.ok { color: var(--success); background: var(--success-soft); }
.claim-status.review { color: var(--warning); background: var(--warning-soft); }
.claim-status.blocked { color: var(--danger); background: var(--danger-soft); }
.claim-meta { display: flex; flex-wrap: wrap; gap: 4px 8px; margin-top: 5px; color: var(--muted); font-size: 11px; }
.claim-hint { margin-top: 8px; color: var(--muted); font-size: 11px; }
.empty-claims {
  margin-top: 10px;
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--bg);
  border: 1px dashed var(--border);
  color: var(--muted);
  font-size: 11.5px;
}
</style>
