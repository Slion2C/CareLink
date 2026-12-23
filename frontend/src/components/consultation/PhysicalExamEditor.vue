<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import {
  emptyPhysicalExam,
  parsePhysicalExam,
  serializePhysicalExam,
  validatePhysicalExam,
  type PhysicalExamForm,
  type VitalField,
} from '@/utils/physicalExam'

const props = withDefaults(defineProps<{
  modelValue: string
  disabled?: boolean
}>(), {
  disabled: false,
})

const emit = defineEmits<{
  (e: 'update:modelValue', value: string): void
}>()

const form = reactive<PhysicalExamForm>(parsePhysicalExam(props.modelValue))
const helpOpen = ref(false)

watch(
  () => props.modelValue,
  (value) => {
    if (value === serializePhysicalExam(form)) {
      return
    }
    const parsed = parsePhysicalExam(value ?? '')
    Object.assign(form, parsed)
  },
  { flush: 'sync' },
)

function emitChange() {
  emit('update:modelValue', serializePhysicalExam(form))
}

const issues = computed(() => validatePhysicalExam(form))
function issueLevel(field: VitalField): string {
  const issue = issues.value.find((item) => item.field === field)
  return issue ? `is-${issue.level}` : ''
}

function clearAll() {
  Object.assign(form, emptyPhysicalExam())
  emitChange()
}
</script>

<template>
  <div class="physical-exam-editor" :class="{ 'is-disabled': disabled }">
    <div class="physical-exam-heading">
      <div>
        <strong>结构化体格检查</strong>
        <small>未测量或未检查的项目请保留为空，不自动填写"正常"</small>
      </div>
      <el-button v-if="!disabled" link type="primary" size="small" @click="clearAll">清空</el-button>
    </div>

    <div class="vitals-grid" aria-label="生命体征">
      <label class="vital-field">
        <span>体温</span>
        <div class="unit-input" :class="issueLevel('temperature')">
          <input
            v-model="form.temperature"
            :disabled="disabled"
            inputmode="decimal"
            placeholder="未测"
            aria-label="体温"
            @input="emitChange"
          />
          <em>℃</em>
        </div>
      </label>
      <label class="vital-field">
        <span>脉搏</span>
        <div class="unit-input" :class="issueLevel('pulse')">
          <input
            v-model="form.pulse"
            :disabled="disabled"
            inputmode="numeric"
            placeholder="未测"
            aria-label="脉搏"
            @input="emitChange"
          />
          <em>次/分</em>
        </div>
      </label>
      <label class="vital-field">
        <span>呼吸</span>
        <div class="unit-input" :class="issueLevel('respiration')">
          <input
            v-model="form.respiration"
            :disabled="disabled"
            inputmode="numeric"
            placeholder="未测"
            aria-label="呼吸"
            @input="emitChange"
          />
          <em>次/分</em>
        </div>
      </label>
      <label class="vital-field">
        <span>血压</span>
        <div class="blood-pressure-input" :class="issueLevel('systolic') || issueLevel('diastolic')">
          <input
            v-model="form.systolic"
            :disabled="disabled"
            inputmode="numeric"
            placeholder="收缩压"
            aria-label="收缩压"
            @input="emitChange"
          />
          <b>/</b>
          <input
            v-model="form.diastolic"
            :disabled="disabled"
            inputmode="numeric"
            placeholder="舒张压"
            aria-label="舒张压"
            @input="emitChange"
          />
          <em>mmHg</em>
        </div>
      </label>
      <label class="vital-field">
        <span>SpO₂</span>
        <div class="unit-input" :class="issueLevel('spo2')">
          <input
            v-model="form.spo2"
            :disabled="disabled"
            inputmode="numeric"
            placeholder="未测"
            aria-label="血氧饱和度"
            @input="emitChange"
          />
          <em>%</em>
        </div>
      </label>
      <label class="vital-field">
        <span>疼痛评分</span>
        <div class="unit-input" :class="issueLevel('pain')">
          <input
            v-model="form.pain"
            :disabled="disabled"
            inputmode="numeric"
            placeholder="未评"
            aria-label="疼痛评分"
            @input="emitChange"
          />
          <em>/10</em>
        </div>
      </label>
    </div>

    <ul v-if="issues.length" class="vital-issues" aria-label="生命体征校验提示">
      <li v-for="issue in issues" :key="issue.field + issue.message" :class="`is-${issue.level}`">
        {{ issue.message }}
      </li>
    </ul>

    <div class="exam-note-grid">
      <label>
        <span>一般情况</span>
        <textarea
          v-model="form.general"
          :disabled="disabled"
          rows="2"
          placeholder="意识、精神、营养、体位、步态、皮肤黏膜等；未检查请留空"
          aria-label="一般情况"
          @input="emitChange"
        ></textarea>
      </label>
      <label>
        <span>重点查体</span>
        <textarea
          v-model="form.focused"
          :disabled="disabled"
          rows="2"
          placeholder="根据主诉记录相关专科查体，如心肺、腹部或神经系统；未检查请留空"
          aria-label="重点查体"
          @input="emitChange"
        ></textarea>
      </label>
    </div>

    <div class="physical-exam-help">
      <button type="button" class="help-toggle" @click="helpOpen = !helpOpen">
        医院记录口径 {{ helpOpen ? '▾' : '▸' }}
      </button>
      <p v-if="helpOpen">
        生命体征来自实际测量或分诊数据；一般情况和重点查体只记录实际完成的检查。
        未测量或未检查项目严格留空，绝不自动填写"正常"。检查/检验结果请写入病历或检查单，不混入体格检查。
      </p>
    </div>
  </div>
</template>

<style scoped>
.physical-exam-editor {
  padding: 14px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: color-mix(in oklch, var(--bg) 55%, var(--surface));
}

.physical-exam-editor.is-disabled {
  opacity: 0.78;
}

.physical-exam-heading {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 12px;
}

.physical-exam-heading strong {
  display: block;
  font-size: 13px;
  color: var(--fg);
}

.physical-exam-heading small {
  display: block;
  margin-top: 2px;
  color: var(--muted);
  font-size: 11px;
}

.vitals-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
}

.vital-field,
.exam-note-grid label {
  display: grid;
  gap: 4px;
  min-width: 0;
}

.vital-field > span,
.exam-note-grid label > span {
  color: var(--muted);
  font-size: 11px;
  font-weight: 500;
}

.unit-input,
.blood-pressure-input {
  display: flex;
  align-items: center;
  min-width: 0;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--surface);
  transition: border-color 0.15s, box-shadow 0.15s;
}

.unit-input:focus-within,
.blood-pressure-input:focus-within {
  border-color: var(--accent);
  box-shadow: 0 0 0 3px var(--accent-soft);
}

.unit-input input,
.blood-pressure-input input {
  width: 100%;
  min-width: 0;
  border: 0;
  outline: 0;
  background: transparent;
  color: var(--fg);
  padding: 7px 8px;
  font-family: var(--font-mono);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}

.unit-input input:disabled,
.blood-pressure-input input:disabled,
.exam-note-grid textarea:disabled {
  cursor: not-allowed;
  opacity: 0.7;
}

.unit-input em,
.blood-pressure-input em {
  flex: 0 0 auto;
  padding-right: 8px;
  color: var(--muted);
  font: 10px/1 var(--font-body);
  font-style: normal;
}

.blood-pressure-input b {
  color: var(--muted);
  font-size: 12px;
  font-weight: 400;
}

.exam-note-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
  margin-top: 10px;
}

.exam-note-grid textarea {
  width: 100%;
  min-height: 62px;
  resize: vertical;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--surface);
  color: var(--fg);
  font: 12px/1.5 var(--font-body);
  outline: none;
}

.exam-note-grid textarea:focus {
  border-color: var(--accent);
  box-shadow: 0 0 0 3px var(--accent-soft);
}

.physical-exam-help {
  margin-top: 8px;
  font-size: 11px;
  color: var(--muted);
}

.help-toggle {
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--accent);
  font-size: 11px;
  cursor: pointer;
}

.physical-exam-help p {
  margin: 5px 0 0;
  line-height: 1.55;
}

@media (max-width: 720px) {
  .vitals-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .exam-note-grid {
    grid-template-columns: 1fr;
  }
}
.unit-input.is-abnormal,
.blood-pressure-input.is-abnormal {
  border-color: #d97706;
  box-shadow: 0 0 0 3px rgb(217 119 6 / 0.15);
}

.unit-input.is-invalid,
.blood-pressure-input.is-invalid {
  border-color: #dc2626;
  box-shadow: 0 0 0 3px rgb(220 38 38 / 0.15);
}

.vital-issues {
  margin: 8px 0 0;
  padding: 0;
  list-style: none;
  font-size: 11px;
}

.vital-issues .is-abnormal { color: #b45309; }
.vital-issues .is-invalid { color: #dc2626; font-weight: 600; }
</style>
