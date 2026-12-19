<template>
  <div class="psb-root" :class="{ 'psb-compact': compact }">
    <div v-if="label" class="psb-label">{{ label }}</div>
    <div class="psb-list" role="tablist" aria-label="切换在院患者">
      <button
        v-if="allowAll"
        type="button"
        role="tab"
        :aria-selected="modelValue === ''"
        class="psb-chip psb-all"
        :class="{ active: modelValue === '' }"
        @click="select('')"
      >
        <span class="psb-all-dot"></span>
        <span>全部患者</span>
      </button>

      <button
        v-for="p in patients"
        :key="p.admissionNo"
        type="button"
        role="tab"
        :aria-selected="modelValue === p.admissionNo"
        class="psb-chip"
        :class="[
          { active: modelValue === p.admissionNo },
          p.severity ? `sev-${severityKey(p.severity)}` : '',
        ]"
        :title="`${p.patientName}（${p.admissionNo}）${p.diagnosis ? ' · ' + p.diagnosis : ''}`"
        @click="select(p.admissionNo)"
      >
        <span class="psb-avatar" :class="p.severity ? `av-${severityKey(p.severity)}` : ''">
          {{ p.patientName.slice(0, 1) }}
        </span>
        <span class="psb-info">
          <span class="psb-top">
            <strong class="psb-name">{{ p.patientName }}</strong>
            <span class="psb-bed mono">{{ p.bedCode || '待分床' }}</span>
          </span>
          <span v-if="!compact && (p.gender || p.age || p.admissionNo)" class="psb-sub mono">
            <template v-if="p.gender || p.age">{{ p.gender }}{{ p.age ? `${p.age}岁` : '' }} · </template>
            {{ shortAdm(p.admissionNo) }}
          </span>
        </span>
        <span v-if="p.allergies && p.allergies.length" class="psb-allergy-dot" :title="`过敏：${p.allergies.join('、')}`">
          敏
        </span>
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
import type { SeverityLevel } from '@/types'

export interface SwitchablePatient {
  admissionNo: string
  patientName: string
  bedCode?: string | null
  gender?: string
  age?: number
  severity?: SeverityLevel
  diagnosis?: string
  allergies?: string[]
}

defineProps<{
  modelValue: string
  patients: SwitchablePatient[]
  allowAll?: boolean
  compact?: boolean
  label?: string
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', value: string): void
  (e: 'change', value: string): void
}>()

function select(val: string) {
  emit('update:modelValue', val)
  emit('change', val)
}

function severityKey(s: SeverityLevel) {
  if (s === 'CRITICAL') return 'critical'
  if (s === 'SERIOUS') return 'serious'
  return 'stable'
}

function shortAdm(admNo: string) {
  return admNo.length > 9 ? `…${admNo.slice(-6)}` : admNo
}
</script>

<style scoped>
.psb-root {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.psb-root.psb-compact {
  flex-direction: column;
  align-items: stretch;
  gap: 6px;
}
.psb-label {
  font-size: 11px;
  font-weight: 600;
  color: var(--muted);
  white-space: nowrap;
}
.psb-list {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.psb-compact .psb-list {
  flex-direction: column;
  align-items: stretch;
  gap: 5px;
}
.psb-chip {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 5px 10px 5px 6px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--surface);
  color: var(--fg);
  cursor: pointer;
  transition: all 0.16s ease;
  text-align: left;
  font-family: inherit;
}
.psb-compact .psb-chip {
  width: 100%;
  padding: 6px 8px;
}
.psb-chip:hover {
  border-color: color-mix(in oklch, var(--accent) 55%, var(--border));
  background: color-mix(in oklch, var(--accent) 5%, var(--surface));
}
.psb-chip.active {
  border-color: var(--accent);
  background: color-mix(in oklch, var(--accent) 10%, var(--surface));
  box-shadow: 0 0 0 2px color-mix(in oklch, var(--accent) 18%, transparent);
}
.psb-all {
  padding: 6px 12px;
  font-size: 12px;
  font-weight: 600;
}
.psb-all-dot {
  width: 8px;
  height: 8px;
  border-radius: 99px;
  background: var(--muted);
}
.psb-all.active .psb-all-dot {
  background: var(--accent);
}
.psb-avatar {
  width: 24px;
  height: 24px;
  border-radius: 99px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  font-weight: 700;
  color: #fff;
  background: var(--accent);
  flex-shrink: 0;
}
.psb-avatar.av-stable {
  background: oklch(54% 0.13 158);
}
.psb-avatar.av-serious {
  background: oklch(62% 0.15 62);
}
.psb-avatar.av-critical {
  background: oklch(55% 0.19 25);
}
.psb-info {
  display: flex;
  flex-direction: column;
  line-height: 1.2;
  min-width: 0;
  flex: 1;
}
.psb-top {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}
.psb-name {
  font-size: 12.5px;
  font-weight: 600;
  white-space: nowrap;
}
.psb-bed {
  font-size: 10.5px;
  padding: 1px 5px;
  border-radius: 4px;
  background: color-mix(in oklch, var(--accent) 10%, var(--bg));
  color: var(--accent);
  font-weight: 600;
  white-space: nowrap;
}
.psb-sub {
  font-size: 10px;
  color: var(--muted);
  margin-top: 1px;
  white-space: nowrap;
}
.psb-allergy-dot {
  font-size: 10px;
  font-weight: 700;
  line-height: 1;
  padding: 2px 4px;
  border-radius: 4px;
  background: color-mix(in oklch, var(--danger) 14%, var(--surface));
  color: var(--danger);
  border: 1px solid color-mix(in oklch, var(--danger) 35%, transparent);
  flex-shrink: 0;
}
</style>
