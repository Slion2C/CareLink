<script setup lang="ts">
import type { EmrFullViewer } from '@/composables/useEmrFullViewer'

const props = defineProps<{
  viewer: EmrFullViewer
}>()

const emit = defineEmits<{
  (e: 'edit'): void
}>()

function closeDrawer() {
  props.viewer.close()
}

function goEdit() {
  if (!props.viewer.record.value) {
    return
  }
  emit('edit')
}
</script>

<template>
  <el-drawer
    :model-value="viewer.open.value"
    title="完整病历"
    size="760px"
    append-to-body
    @close="closeDrawer"
  >
    <div class="emr-full-drawer">
      <div v-if="viewer.loading.value" class="drawer-loading">正在按需加载完整病历…</div>
      <el-alert
        v-if="viewer.errorMessage.value"
        type="error"
        :closable="false"
        show-icon
        :title="viewer.errorMessage.value"
        class="drawer-alert"
      />

      <template v-if="viewer.record.value">
        <header class="record-header">
          <div class="record-title-row">
            <div>
              <span class="eyebrow">FULL EMR RECORD</span>
              <h3>{{ viewer.record.value.title }}</h3>
            </div>
            <span class="status-pill">{{ viewer.record.value.status || 'UNKNOWN' }}</span>
          </div>
          <dl class="record-meta">
            <div>
              <dt>病历编号</dt>
              <dd>{{ viewer.record.value.recordNo || '—' }}</dd>
            </div>
            <div>
              <dt>病历类别</dt>
              <dd>{{ viewer.record.value.emrCategory || '—' }}</dd>
            </div>
            <div>
              <dt>文书类型</dt>
              <dd>{{ viewer.record.value.recordType || '—' }}</dd>
            </div>
            <div>
              <dt>病历日期</dt>
              <dd>{{ viewer.record.value.recordDate || '—' }}</dd>
            </div>
            <div>
              <dt>创建来源</dt>
              <dd>{{ viewer.record.value.creationSource || '—' }}</dd>
            </div>
            <div>
              <dt>当前版本</dt>
              <dd>v{{ viewer.selectedVersion.value?.versionNo ?? '—' }}</dd>
            </div>
            <div>
              <dt>内容哈希</dt>
              <dd class="hash-text">{{ viewer.selectedVersion.value?.contentHash?.slice(0, 12) || '—' }}</dd>
            </div>
          </dl>
        </header>

        <div v-if="viewer.versions.value.length" class="version-bar">
          <span class="version-label">版本切换</span>
          <el-button
            v-for="version in viewer.versions.value"
            :key="version.versionId"
            size="small"
            :type="version.versionNo === viewer.selectedVersionNo.value ? 'primary' : ''"
            :plain="version.versionNo !== viewer.selectedVersionNo.value"
            @click="viewer.selectVersion(version.versionNo)"
          >
            v{{ version.versionNo }} · {{ version.versionStatus || version.source }}
          </el-button>
        </div>

        <div v-if="viewer.selectedVersion.value" class="section-list">
          <article
            v-for="section in viewer.selectedVersion.value.sections"
            :key="section.code"
            class="emr-section-card"
          >
            <header class="section-head">
              <strong>{{ section.title || section.code }}</strong>
              <span>{{ section.code }}</span>
            </header>
            <p v-if="section.content && section.content.trim()" class="section-content">
              {{ section.content }}
            </p>
            <p v-else class="empty-section">未填写</p>
          </article>
        </div>
        <div v-else class="section-empty">暂无可展示的病历版本内容</div>

        <details class="evidence-panel">
          <summary>
            AI 证据链（{{ viewer.evidences.value.length }}）
          </summary>
          <div v-if="viewer.evidenceWarning.value" class="evidence-warning">
            {{ viewer.evidenceWarning.value }}
          </div>
          <div v-if="!viewer.evidences.value.length" class="evidence-empty">暂无证据链</div>
          <ul v-else class="evidence-list">
            <li v-for="item in viewer.evidences.value" :key="item.evidenceId">
              <span class="evidence-code">{{ item.sectionCode || '—' }}</span>
              <span class="evidence-source">{{ item.sourceType }} · {{ item.supportStatus }}</span>
              <span v-if="item.excerpt" class="evidence-excerpt">{{ item.excerpt }}</span>
            </li>
          </ul>
        </details>
      </template>

      <div class="drawer-footer">
        <el-button
          size="small"
          type="primary"
          :disabled="!viewer.record.value"
          @click="goEdit"
        >
          前往电子病历工作台编辑/签名
        </el-button>
        <el-button size="small" @click="closeDrawer">关闭</el-button>
      </div>
    </div>
  </el-drawer>
</template>

<style scoped>
.emr-full-drawer {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.drawer-loading {
  color: var(--muted);
  font-size: 12px;
}

.record-header {
  padding: 14px 16px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: color-mix(in oklch, var(--bg) 55%, var(--surface));
}

.record-title-row {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
}

.record-title-row h3 {
  margin: 4px 0 0;
  font: 700 17px/1.3 var(--font-display);
}

.status-pill {
  flex: 0 0 auto;
  padding: 3px 9px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 11px;
  font-weight: 600;
}

.record-meta {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: 8px 12px;
  margin: 12px 0 0;
}

.record-meta dt {
  color: var(--muted);
  font-size: 10px;
}

.record-meta dd {
  margin: 2px 0 0;
  color: var(--fg);
  font-size: 12px;
  word-break: break-all;
}

.hash-text {
  font-family: var(--font-mono);
}

.version-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.version-label {
  color: var(--muted);
  font-size: 11px;
}

.section-list {
  display: grid;
  gap: 10px;
}

.emr-section-card {
  padding: 11px 12px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface);
}

.section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 6px;
}

.section-head span {
  color: var(--muted);
  font-family: var(--font-mono);
  font-size: 10px;
}

.section-content {
  margin: 0;
  color: var(--fg);
  font-size: 13px;
  line-height: 1.65;
  white-space: pre-wrap;
}

.empty-section {
  margin: 0;
  color: var(--muted);
  font-size: 12px;
  font-style: italic;
}

.section-empty {
  color: var(--muted);
  font-size: 12px;
}

.evidence-panel {
  padding: 10px 12px;
  border: 1px dashed var(--border);
  border-radius: var(--radius-md);
  background: color-mix(in oklch, var(--accent-soft) 35%, var(--surface));
}

.evidence-panel summary {
  cursor: pointer;
  color: var(--fg);
  font-size: 12px;
  font-weight: 600;
}

.evidence-warning {
  margin-top: 8px;
  color: var(--warning);
  font-size: 11px;
}

.evidence-empty {
  margin-top: 8px;
  color: var(--muted);
  font-size: 11px;
}

.evidence-list {
  display: grid;
  gap: 8px;
  margin: 10px 0 0;
  padding: 0;
  list-style: none;
}

.evidence-list li {
  display: grid;
  gap: 2px;
  padding: 8px;
  border-radius: 8px;
  background: var(--surface);
  font-size: 11px;
}

.evidence-code {
  color: var(--accent);
  font-family: var(--font-mono);
}

.evidence-source {
  color: var(--muted);
}

.evidence-excerpt {
  color: var(--fg);
  line-height: 1.5;
}

.drawer-footer {
  display: flex;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 8px;
  padding-top: 10px;
  border-top: 1px solid var(--border);
}
</style>
