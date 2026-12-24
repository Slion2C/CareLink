<script setup lang="ts">
import { fmtDateTime, labelOf } from '@/utils/labels'
import { computed, ref } from 'vue'
import type { EmrPatientBox, EmrTimelineItem } from '../../api/emr'
import type { AllergyProfileView } from '../../api/allergy'
import {
  allergyStatusLabel,
  clampEmrBookPage,
  emrCategoryLabel,
  recordStatusLabel,
  type EmrBookPage,
} from './emrPatientTimeline'

const props = defineProps<{
  patient: EmrPatientBox
  pages: EmrBookPage[]
  pageIndex: number
  allergyProfile: AllergyProfileView | null
  allergyLoading: boolean
  allergyError: string
  canOpenRecord: (item: EmrTimelineItem) => boolean
  readonlyHint?: (item: EmrTimelineItem) => string
}>()

const emit = defineEmits<{
  (e: 'update:pageIndex', index: number): void
  (e: 'open-record', item: EmrTimelineItem): void
  (e: 'retry-allergy'): void
}>()

const currentIndex = computed(() => clampEmrBookPage(props.pageIndex, props.pages.length))
const totalPages = computed(() => props.pages.length)
const currentPage = computed(() => props.pages[currentIndex.value] ?? null)
const currentItem = computed<EmrTimelineItem | null>(() => (
  currentPage.value?.kind === 'RECORD' ? currentPage.value.item : null
))
const turnDirection = ref<'next' | 'prev'>('next')

function goTo(index: number) {
  const target = clampEmrBookPage(index, props.pages.length)
  if (target === currentIndex.value) {
    return
  }
  turnDirection.value = target > currentIndex.value ? 'next' : 'prev'
  emit('update:pageIndex', target)
}

function prevPage() {
  if (currentIndex.value <= 0) {
    return
  }
  goTo(currentIndex.value - 1)
}

function nextPage() {
  if (currentIndex.value >= totalPages.value - 1) {
    return
  }
  goTo(currentIndex.value + 1)
}

function handleKeydown(event: KeyboardEvent) {
  if (event.key === 'ArrowLeft') {
    event.preventDefault()
    prevPage()
  } else if (event.key === 'ArrowRight') {
    event.preventDefault()
    nextPage()
  }
}
</script>

<template>
  <div
    class="emr-book"
    tabindex="0"
    role="region"
    aria-label="患者病历书本"
    @keydown="handleKeydown"
  >
    <header class="emr-book__toolbar">
      <div class="emr-book__bookmark">
        <span class="emr-book__bookmark-dot" aria-hidden="true"></span>
        <strong>{{ patient.patientName || '患者未命名' }} · 病历书</strong>
      </div>
      <nav class="emr-book__toc" aria-label="病历目录">
        <span class="emr-book__toc-label">目录</span>
        <button
          v-for="(page, index) in pages"
          :key="page.key"
          type="button"
          class="emr-book__toc-item"
          :class="{ active: index === currentIndex }"
          @click="goTo(index)"
        >
          {{ index + 1 }}. {{ page.title }}
        </button>
      </nav>
      <div class="emr-book__pager" aria-live="polite">
        第 {{ currentIndex + 1 }} / {{ totalPages }} 页
      </div>
    </header>

    <div class="emr-book__body">
      <button
        type="button"
        class="emr-book__turn emr-book__turn--prev"
        :disabled="currentIndex <= 0"
        @click="prevPage"
      >
        上一页
      </button>

      <div class="emr-book__stage">
        <Transition :name="turnDirection === 'next' ? 'flip-next' : 'flip-prev'" mode="out-in">
          <article
            v-if="currentPage"
            :key="currentPage.key"
            class="emr-book__page"
            :class="currentPage.kind === 'PROFILE' ? 'is-profile' : 'is-record'"
          >
            <template v-if="currentPage.kind === 'PROFILE'">
              <div class="emr-book__page-heading">
                <span class="emr-book__page-kind">患者档案 · 第 1 页</span>
                <h3>{{ currentPage.title }}</h3>
              </div>

              <dl class="emr-book__profile">
                <div>
                  <dt>姓名</dt>
                  <dd>{{ patient.patientName || '患者未命名' }}</dd>
                </div>
                <div>
                  <dt>住院号</dt>
                  <dd>{{ patient.inpatientNo }}</dd>
                </div>
                <div>
                  <dt>患者编号</dt>
                  <dd>{{ patient.patientId }}</dd>
                </div>
                <div>
                  <dt>诊断</dt>
                  <dd>{{ patient.admissionDiagnosisName || '未填写诊断' }}</dd>
                </div>
                <div>
                  <dt>病区 / 床位</dt>
                  <dd>{{ patient.wardId ? '已分配病区' : '未分配' }} / {{ patient.bedId ? '已分床' : '未分床' }}</dd>
                </div>
                <div>
                  <dt>入科时间</dt>
                  <dd>{{ fmtDateTime(patient.admissionTime) }}</dd>
                </div>
                <div>
                  <dt>状态</dt>
                  <dd>{{ labelOf(patient.status) }}</dd>
                </div>
              </dl>

              <section class="emr-book__allergy">
                <div class="emr-book__section-heading">
                  <h4>过敏史</h4>
                  <span class="emr-book__allergy-badge">{{ allergyStatusLabel(allergyProfile?.allergyStatus) }}</span>
                </div>
                <div v-if="allergyLoading" class="emr-book__state">过敏史加载中…</div>
                <template v-else>
                  <div v-if="allergyError" class="emr-book__allergy-error">
                    <el-alert type="warning" show-icon :title="allergyError" :closable="false" />
                    <el-button size="small" @click="emit('retry-allergy')">重试</el-button>
                  </div>
                  <template v-if="allergyProfile">
                    <div
                      class="emr-book__allergy-status"
                      :class="`is-${(allergyProfile.allergyStatus || 'unknown').toLowerCase()}`"
                    >
                      {{ allergyStatusLabel(allergyProfile.allergyStatus) }}
                    </div>
                    <ul v-if="allergyProfile.items.length" class="emr-book__allergy-items">
                      <li v-for="allergy in allergyProfile.items" :key="allergy.allergyId">
                        <strong>{{ allergy.allergenName }}</strong>
                        <span>{{ labelOf(allergy.allergyType) }} · {{ labelOf(allergy.severity) }} · {{ labelOf(allergy.status) }}</span>
                        <span>反应：{{ allergy.reaction || '未记录' }}</span>
                      </li>
                    </ul>
                    <p
                      v-else-if="allergyProfile.allergyStatus === 'NONE_KNOWN'"
                      class="emr-book__state"
                    >
                      未记录已知过敏
                    </p>
                    <p
                      v-else-if="allergyProfile.allergyStatus === 'UNKNOWN'"
                      class="emr-book__state emr-book__state--warning"
                    >
                      过敏史未核实，禁止默认视为无过敏
                    </p>
                    <p v-else class="emr-book__state">暂未记录过敏条目</p>
                  </template>
                  <p v-else class="emr-book__state">过敏史未获取</p>
                </template>
              </section>
            </template>

            <template v-else-if="currentPage.kind === 'RECORD' && currentItem">
              <div class="emr-book__record-meta">
                <span class="emr-book__record-date">{{ currentItem.record.recordDate || '日期未填写' }}</span>
                <el-tag
                  size="small"
                  :type="currentItem.record.emrCategory === 'INPATIENT' ? 'primary' : 'info'"
                >
                  {{ emrCategoryLabel(currentItem.record.emrCategory) }}
                </el-tag>
                <el-tag
                  size="small"
                  :type="currentItem.record.status === 'SIGNED' ? 'success' : 'warning'"
                >
                  {{ recordStatusLabel(currentItem.record.status) }}
                </el-tag>
                <el-tag v-if="currentIndex === 1" size="small" type="success" effect="dark">最近</el-tag>
              </div>

              <div class="emr-book__page-heading">
                <span class="emr-book__page-kind">病历记录 · 第 {{ currentIndex + 1 }} 页</span>
                <h3>{{ currentPage.title }}</h3>
              </div>

              <p class="emr-book__record-doc-meta">
                文书类型 {{ currentItem.record.recordType || '未填写' }} ·
                科室 {{ currentItem.record.departmentId || '未填写' }} ·
                医生 {{ currentItem.record.authorDoctorId || '未填写' }} ·
                版本 v{{ currentItem.latestVersionNo }}
              </p>

              <div class="emr-book__record-actions">
                <el-button
                  size="small"
                  :disabled="!canOpenRecord(currentItem)"
                  @click="emit('open-record', currentItem)"
                >
                  打开病历/编辑
                </el-button>
                <span v-if="readonlyHint?.(currentItem)" class="emr-book__readonly-hint">
                  {{ readonlyHint(currentItem) }}
                </span>
              </div>

              <div v-if="currentItem.sections.length" class="emr-book__sections">
                <section
                  v-for="section in currentItem.sections"
                  :key="section.code"
                  class="emr-book__section"
                >
                  <h5>{{ section.title }}</h5>
                  <p class="emr-book__section-content">{{ section.content }}</p>
                </section>
              </div>
              <p v-else class="emr-book__state">暂无章节内容</p>
            </template>
          </article>
        </Transition>
      </div>

      <button
        type="button"
        class="emr-book__turn emr-book__turn--next"
        :disabled="currentIndex >= totalPages - 1"
        @click="nextPage"
      >
        下一页
      </button>
    </div>
  </div>
</template>

<style scoped>
.emr-book {
  position: relative;
  display: grid;
  gap: 14px;
  padding: 18px;
  border: 1px solid var(--border);
  border-radius: 16px;
  background:
    linear-gradient(135deg, color-mix(in oklch, var(--accent) 8%, var(--surface)), var(--surface) 42%, color-mix(in oklch, var(--warning) 7%, var(--surface)));
  box-shadow: 0 18px 40px rgba(31, 41, 55, 0.12), 0 2px 0 rgba(255, 255, 255, 0.6) inset;
  perspective: 1600px;
  outline: none;
}

.emr-book:focus-visible {
  box-shadow: 0 0 0 2px var(--accent), 0 18px 40px rgba(31, 41, 55, 0.12);
}

.emr-book__toolbar {
  display: grid;
  grid-template-columns: minmax(160px, auto) minmax(0, 1fr) auto;
  align-items: center;
  gap: 12px;
  padding-bottom: 12px;
  border-bottom: 1px solid var(--border);
}

.emr-book__bookmark {
  display: flex;
  align-items: center;
  gap: 8px;
  color: var(--fg);
  font-size: 13px;
}

.emr-book__bookmark-dot {
  width: 9px;
  height: 9px;
  border-radius: 50%;
  background: var(--accent);
  box-shadow: 0 0 0 3px color-mix(in oklch, var(--accent) 18%, transparent);
}

.emr-book__toc {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  overflow-x: auto;
  padding-bottom: 2px;
  scrollbar-width: thin;
}

.emr-book__toc-label {
  flex: 0 0 auto;
  color: var(--muted);
  font-size: 11px;
  font-weight: 700;
}

.emr-book__toc-item {
  flex: 0 0 auto;
  max-width: 220px;
  padding: 5px 9px;
  border: 1px solid var(--border);
  border-radius: 999px;
  background: var(--surface);
  color: var(--muted);
  font-size: 11px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  cursor: pointer;
}

.emr-book__toc-item:hover {
  border-color: var(--accent);
  color: var(--fg);
}

.emr-book__toc-item.active {
  border-color: var(--accent);
  background: var(--accent);
  color: #fff;
}

.emr-book__pager {
  color: var(--fg);
  font-size: 12px;
  font-weight: 600;
  white-space: nowrap;
}

.emr-book__body {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto;
  align-items: center;
  gap: 12px;
}

.emr-book__turn {
  padding: 10px 12px;
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--surface);
  color: var(--fg);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  box-shadow: 0 2px 8px rgba(31, 41, 55, 0.06);
  transition: border-color 0.15s ease, transform 0.15s ease;
}

.emr-book__turn:hover:not(:disabled) {
  border-color: var(--accent);
  transform: translateY(-1px);
}

.emr-book__turn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.emr-book__stage {
  position: relative;
  min-width: 0;
  padding: 0 10px 8px 14px;
  transform-style: preserve-3d;
  perspective: 1600px;
}

.emr-book__stage::before {
  content: '';
  position: absolute;
  top: 8px;
  bottom: 6px;
  left: 4px;
  width: 8px;
  border-radius: 6px;
  background: linear-gradient(90deg, rgba(31, 41, 55, 0.16), rgba(31, 41, 55, 0.03));
}

.emr-book__stage::after {
  content: '';
  position: absolute;
  right: 4px;
  bottom: 0;
  left: 18px;
  height: 6px;
  border-radius: 0 0 8px 8px;
  background: repeating-linear-gradient(
    to bottom,
    color-mix(in oklch, var(--border) 75%, transparent) 0,
    color-mix(in oklch, var(--border) 75%, transparent) 1px,
    transparent 1px,
    transparent 3px
  );
}

.emr-book__page {
  position: relative;
  min-height: 360px;
  padding: 22px 24px 26px;
  border: 1px solid color-mix(in oklch, var(--border) 82%, #b79b6c);
  border-radius: 4px 14px 14px 4px;
  background:
    linear-gradient(90deg, rgba(153, 121, 78, 0.10), transparent 18px),
    linear-gradient(180deg, #fffdf8, #fbf6ea);
  color: #2f2a22;
  box-shadow: 0 12px 24px rgba(31, 41, 55, 0.12), 0 1px 0 rgba(255, 255, 255, 0.85) inset;
  transform-style: preserve-3d;
  backface-visibility: hidden;
}

.emr-book__page.is-record {
  background:
    linear-gradient(90deg, rgba(108, 130, 144, 0.10), transparent 18px),
    linear-gradient(180deg, #fffefa, #f7f9f7);
}

.emr-book__page-heading h3 {
  margin: 4px 0 0;
  color: #2f2a22;
  font-size: 18px;
  line-height: 1.35;
}

.emr-book__page-kind {
  color: #8a6a3f;
  font: 700 10px/1.2 var(--font-mono);
  letter-spacing: 0.08em;
}

.emr-book__profile {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px 18px;
  margin: 18px 0;
}

.emr-book__profile div {
  display: grid;
  gap: 2px;
  padding-bottom: 8px;
  border-bottom: 1px dashed rgba(138, 106, 63, 0.28);
}

.emr-book__profile dt {
  color: #8a7b66;
  font-size: 10px;
  font-weight: 700;
}

.emr-book__profile dd {
  margin: 0;
  color: #2f2a22;
  font-size: 13px;
  line-height: 1.55;
  word-break: break-word;
}

.emr-book__allergy {
  display: grid;
  gap: 10px;
  padding: 14px;
  border: 1px solid rgba(138, 106, 63, 0.25);
  border-radius: 10px;
  background: rgba(255, 255, 255, 0.58);
}

.emr-book__section-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.emr-book__section-heading h4 {
  margin: 0;
  font-size: 13px;
}

.emr-book__allergy-badge {
  padding: 3px 8px;
  border-radius: 999px;
  background: rgba(138, 106, 63, 0.12);
  color: #6f5738;
  font-size: 10px;
  font-weight: 600;
}

.emr-book__allergy-error {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.emr-book__allergy-status {
  display: inline-flex;
  align-items: center;
  width: fit-content;
  padding: 4px 10px;
  border-radius: 999px;
  background: rgba(47, 42, 34, 0.08);
  color: #2f2a22;
  font-size: 12px;
  font-weight: 600;
}

.emr-book__allergy-status.is-has_allergy {
  background: rgba(180, 35, 24, 0.12);
  color: #9f1f16;
}

.emr-book__allergy-status.is-unknown {
  background: rgba(180, 120, 20, 0.14);
  color: #8a5a00;
}

.emr-book__allergy-items {
  display: grid;
  gap: 8px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.emr-book__allergy-items li {
  display: grid;
  gap: 2px;
  padding: 8px 10px;
  border: 1px solid rgba(138, 106, 63, 0.22);
  border-radius: 8px;
  background: rgba(255, 255, 255, 0.62);
  font-size: 12px;
}

.emr-book__allergy-items li span {
  color: #7a6b57;
  font-size: 11px;
}

.emr-book__state {
  margin: 0;
  color: #7a6b57;
  font-size: 12px;
}

.emr-book__state--warning {
  color: #8a5a00;
  font-weight: 600;
}

.emr-book__record-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 34px;
}

.emr-book__record-date {
  color: #6f5738;
  font: 700 11px/1.2 var(--font-mono);
}

.emr-book__record-doc-meta {
  margin: 10px 0 0;
  color: #7a6b57;
  font-size: 11px;
  line-height: 1.6;
}

.emr-book__record-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin: 12px 0 16px;
}

.emr-book__readonly-hint {
  color: #8a5a00;
  font-size: 11px;
}

.emr-book__sections {
  display: grid;
  gap: 12px;
}

.emr-book__section {
  display: grid;
  gap: 4px;
}

.emr-book__section h5 {
  margin: 0;
  padding-left: 8px;
  border-left: 3px solid #a8895a;
  color: #6f5738;
  font-size: 12px;
  font-weight: 700;
}

.emr-book__section-content {
  margin: 0;
  color: #2f2a22;
  font-size: 13px;
  line-height: 1.75;
  white-space: pre-wrap;
  word-break: break-word;
}

.flip-next-enter-active,
.flip-next-leave-active,
.flip-prev-enter-active,
.flip-prev-leave-active {
  transition: transform 0.38s ease, opacity 0.38s ease;
}

.flip-next-enter-from {
  opacity: 0;
  transform: rotateY(-24deg) translateX(18px);
}

.flip-next-leave-to {
  opacity: 0;
  transform: rotateY(24deg) translateX(-18px);
}

.flip-prev-enter-from {
  opacity: 0;
  transform: rotateY(24deg) translateX(-18px);
}

.flip-prev-leave-to {
  opacity: 0;
  transform: rotateY(-24deg) translateX(18px);
}

@media (max-width: 820px) {
  .emr-book {
    padding: 12px;
  }

  .emr-book__toolbar {
    grid-template-columns: 1fr;
    gap: 8px;
  }

  .emr-book__pager {
    justify-self: start;
  }

  .emr-book__body {
    grid-template-columns: 1fr;
    gap: 10px;
  }

  .emr-book__turn {
    width: 100%;
  }

  .emr-book__stage {
    order: -1;
    padding: 0 4px 8px 10px;
  }

  .emr-book__page {
    min-height: 280px;
    padding: 16px;
  }

  .emr-book__profile {
    grid-template-columns: 1fr;
  }
}
</style>
