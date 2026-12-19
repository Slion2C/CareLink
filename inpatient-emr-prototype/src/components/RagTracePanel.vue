<template>
  <div class="rag-panel">
    <div class="rag-head">
      <div class="rag-title-row">
        <strong>{{ title || '分层 RAG 检索依据' }}</strong>
        <span class="badge badge-accent">Mock Chroma</span>
      </div>
      <div class="rag-pipeline mono">
        <span class="pipe-node active">① Abstract/Skill 粗筛 {{ trace.stage1CandidateCount }}/{{ trace.totalChunkCount }}</span>
        <span class="pipe-sep">→</span>
        <span class="pipe-node active">② 混合检索命中 {{ trace.hits.length }}</span>
        <span class="pipe-sep">→</span>
        <span class="pipe-node pending" title="重排序将在后续后端接入 Cross-Encoder/Reranker 实现">③ Rerank 预留</span>
      </div>
    </div>

    <div v-if="trace.matchedSkills.length" class="skill-row">
      <span class="skill-label">命中 Skill：</span>
      <span
        v-for="sk in trace.matchedSkills"
        :key="sk.id"
        class="badge badge-info"
        :title="sk.abstract"
      >
        {{ sk.name }}
      </span>
    </div>

    <div v-if="trace.degraded" class="rag-degraded">
      <strong>未命中可靠知识库依据（已降级）</strong>
      <span>当前查询未达到置信阈值，系统不自动编造建议，请医师人工核对。</span>
    </div>

    <div v-else-if="trace.hits.length" class="hit-list">
      <div v-for="hit in trace.hits" :key="hit.chunk.id" class="hit-card">
        <div class="hit-top">
          <strong class="hit-doc">{{ hit.chunk.docTitle }}</strong>
          <span class="badge badge-neutral mono">{{ hit.chunk.index.version }}</span>
          <span class="hit-score mono">{{ hit.finalScore.toFixed(2) }}</span>
        </div>
        <div class="hit-abstract">
          <span class="tag-mini">摘要</span>{{ hit.chunk.index.abstract }}
        </div>
        <div v-if="!compact" class="hit-excerpt">{{ hit.chunk.excerpt }}</div>
        <div class="hit-metrics mono">
          <span>语义 {{ hit.semanticScore.toFixed(2) }}</span>
          <span>关键词 {{ hit.keywordScore.toFixed(2) }}</span>
          <span>摘要 {{ hit.abstractScore.toFixed(2) }}</span>
          <span class="tag-rerank">Rerank 待接</span>
        </div>
      </div>
    </div>
    <div v-else class="rag-empty">输入意图或选择场景后，将自动展示分层 RAG 检索过程。</div>
  </div>
</template>

<script setup lang="ts">
import type { RagRetrievalTrace } from '@/types'

defineProps<{
  trace: RagRetrievalTrace
  title?: string
  compact?: boolean
}>()
</script>

<style scoped>
.rag-panel {
  margin-top: 12px;
  padding: 10px 12px;
  border-radius: 10px;
  border: 1px solid color-mix(in oklch, var(--accent) 26%, var(--border));
  background: color-mix(in oklch, var(--accent) 4%, var(--surface));
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.rag-head { display: flex; flex-direction: column; gap: 5px; }
.rag-title-row { display: flex; align-items: center; justify-content: space-between; gap: 6px; font-size: 12.5px; }
.rag-pipeline { display: flex; align-items: center; flex-wrap: wrap; gap: 4px; font-size: 10.5px; }
.pipe-node {
  padding: 2px 6px;
  border-radius: 5px;
  background: var(--surface);
  border: 1px solid var(--border);
  color: var(--muted);
}
.pipe-node.active {
  border-color: color-mix(in oklch, var(--accent) 45%, var(--border));
  color: var(--accent);
  font-weight: 600;
}
.pipe-node.pending { border-style: dashed; opacity: 0.78; }
.pipe-sep { color: var(--muted); }
.skill-row { display: flex; align-items: center; flex-wrap: wrap; gap: 5px; font-size: 11px; }
.skill-label { color: var(--muted); font-weight: 600; }
.rag-degraded {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 8px 10px;
  border-radius: 8px;
  background: color-mix(in oklch, var(--warning) 12%, var(--surface));
  border: 1px solid color-mix(in oklch, var(--warning) 35%, transparent);
  font-size: 11.5px;
  color: var(--fg);
}
.hit-list { display: flex; flex-direction: column; gap: 7px; }
.hit-card {
  padding: 8px 10px;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: var(--surface);
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.hit-top { display: flex; align-items: center; gap: 6px; }
.hit-doc { font-size: 12px; flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.hit-score {
  font-size: 11.5px;
  font-weight: 700;
  color: var(--accent);
  padding: 1px 6px;
  border-radius: 99px;
  background: color-mix(in oklch, var(--accent) 12%, var(--surface));
}
.hit-abstract { font-size: 11.5px; color: var(--fg); line-height: 1.4; }
.hit-excerpt {
  font-size: 11px;
  color: var(--muted);
  line-height: 1.45;
  padding: 5px 7px;
  border-radius: 6px;
  background: var(--bg);
}
.tag-mini {
  font-size: 10px;
  font-weight: 700;
  color: var(--accent);
  background: color-mix(in oklch, var(--accent) 12%, var(--surface));
  padding: 0 4px;
  border-radius: 3px;
  margin-right: 4px;
}
.hit-metrics { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; font-size: 10px; color: var(--muted); }
.tag-rerank { margin-left: auto; font-style: italic; opacity: 0.78; }
.rag-empty { font-size: 11.5px; color: var(--muted); padding: 4px 0; }
</style>
