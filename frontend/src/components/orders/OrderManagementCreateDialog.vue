<script setup lang="ts">
import type { OrderManagementCtx } from '@/components/orders/orderManagementContext'

const props = defineProps<{ ctx: OrderManagementCtx }>()
const {
  createOpen,
  createDialogTitle,
  form,
  ORDER_ITEM_TYPES,
  ORDER_ITEM_TYPE_LABELS,
  itemSuggestions,
  highlightedSuggestionId,
  onItemNameKeydown,
  onItemNameFocus,
  onItemNameBlur,
  suggestionListRef,
  suggestionOptionId,
  highlightedSuggestionIndex,
  applySuggestion,
  orderItemTypeLabel,
  routeLabel,
  frequencyLabel,
  itemCompletionPreview,
  routePreviewLabel,
  ROUTE_OPTIONS,
  FREQUENCY_OPTIONS,
  orders,
  preview,
  createFormal,
  fmtDateTime,
} = props.ctx
</script>

<template>
    <el-dialog v-model="createOpen" class="order-modal" :title="createDialogTitle" width="640px" align-center>
      <el-form label-width="96px">
        <el-form-item label="类型">
          <el-select v-model="form.orderType">
            <el-option label="长期" value="LONG" />
            <el-option label="临时" value="STAT" />
            <el-option label="备用" value="PRN" />
          </el-select>
        </el-form-item>
        <el-form-item label="开始时间">
          <el-input v-model="form.startTime" />
        </el-form-item>
        <el-form-item label="项目类别">
          <el-select v-model="form.items[0].itemType" style="width: 220px">
            <el-option
              v-for="type in ORDER_ITEM_TYPES"
              :key="type"
              :label="ORDER_ITEM_TYPE_LABELS[type]"
              :value="type"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="项目名称">
          <div class="order-name-field">
            <div class="order-name-input-wrap">
              <el-input
                v-model="form.items[0].itemName"
                placeholder="输入项目名称 / 别名 / 编码，如：头孢呋辛、阿司匹林"
                clearable
                role="combobox"
                aria-autocomplete="list"
                aria-label="医嘱项目名称"
                aria-controls="order-item-suggestion-list"
                :aria-expanded="itemSuggestions.length > 0"
                :aria-activedescendant="highlightedSuggestionId"
                @keydown="onItemNameKeydown"
                @focus="onItemNameFocus"
                @blur="onItemNameBlur"
              />
              <ul
                v-if="itemSuggestions.length > 0"
                id="order-item-suggestion-list"
                ref="suggestionListRef"
                class="suggestion-list"
                role="listbox"
                aria-label="医嘱项目候选"
              >
                <li
                  v-for="(item, index) in itemSuggestions"
                  :id="suggestionOptionId(index)"
                  :key="item.itemCode"
                  class="suggestion-item"
                  :class="{ active: index === highlightedSuggestionIndex }"
                  role="option"
                  :aria-selected="index === highlightedSuggestionIndex"
                  @mousedown.prevent="applySuggestion(item)"
                >
                  <span class="suggestion-type">[{{ orderItemTypeLabel(item.itemType) }}]</span>
                  <span class="suggestion-name">{{ item.itemName }}</span>
                  <span class="suggestion-code">{{ item.itemCode }}</span>
                  <span class="suggestion-meta">
                    {{ item.itemType === 'DRUG' ? routeLabel(item.routeCode) : '途径不适用' }} ·
                    {{ frequencyLabel(item.frequencyCode) }}
                  </span>
                </li>
              </ul>
            </div>
            <div class="completion-hint">
              <span>按 <kbd>Tab</kbd> 补全</span>
              <span v-if="itemCompletionPreview" class="completion-preview">
                补全预览：[{{ orderItemTypeLabel(itemCompletionPreview.itemType) }}]
                {{ itemCompletionPreview.itemName }} ·
                {{ itemCompletionPreview.itemCode }} ·
                {{ routePreviewLabel(itemCompletionPreview.routeCode) }} ·
                {{ frequencyLabel(itemCompletionPreview.frequencyCode) }}
              </span>
            </div>
          </div>
        </el-form-item>
        <el-form-item label="项目编码">
          <el-input
            v-model="form.items[0].itemCode"
            placeholder="选择或按 Tab 补全后自动回填，可手工编辑"
          />
        </el-form-item>
        <el-form-item label="途径">
          <div class="route-field">
            <el-select
              v-model="form.items[0].routeCode"
              :disabled="form.items[0].itemType !== 'DRUG'"
              :placeholder="form.items[0].itemType === 'DRUG' ? '选择途径' : '非药品项目不适用'"
              style="width: 220px"
            >
              <el-option
                v-for="option in ROUTE_OPTIONS"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
            <span v-if="form.items[0].itemType !== 'DRUG'" class="muted">
              非药品项目不适用给药途径
            </span>
          </div>
        </el-form-item>
        <el-form-item label="频次">
          <el-select v-model="form.items[0].frequencyCode" placeholder="选择频次" style="width: 220px">
            <el-option
              v-for="option in FREQUENCY_OPTIONS"
              :key="option.value"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="疗程天数">
          <el-input-number v-model="form.items[0].durationDays" :min="1" :max="30" />
        </el-form-item>
        <el-form-item label="单价">
          <el-input-number v-model="form.items[0].unitPrice" :min="0" :precision="2" />
        </el-form-item>
        <el-form-item label="标记">
          <el-checkbox v-model="form.items[0].highRisk">高危</el-checkbox>
          <el-checkbox v-model="form.items[0].skinTestRequired">皮试</el-checkbox>
          <el-checkbox v-model="form.isVerbal">口头</el-checkbox>
          <el-checkbox v-model="form.debtBypassFlag">免欠费</el-checkbox>
        </el-form-item>
        <el-form-item v-if="form.debtBypassFlag" label="欠费绕过理由">
          <el-input
            v-model="form.debtBypassReason"
            type="textarea"
            :rows="2"
            maxlength="200"
            show-word-limit
            placeholder="欠费急抢救绕过理由（主治/主任授权，服务端审计）"
          />
        </el-form-item>
        <el-form-item v-if="form.isVerbal || form.orderType === 'STAT'" label="急诊抢救理由">
          <el-input
            v-model="form.emergencyReason"
            type="textarea"
            :rows="2"
            maxlength="200"
            show-word-limit
            placeholder="急诊抢救/口头医嘱理由（口头医嘱必填，服务端审计）"
          />
        </el-form-item>
      </el-form>
      <div v-if="orders.previewPlans.value.length" class="preview">
        <p>拆分预览 {{ orders.previewPlans.value.length }} 条</p>
        <ul>
          <li v-for="plan in orders.previewPlans.value" :key="`${plan.planDate}-${plan.sequenceNo}`">
            {{ plan.planDate }} {{ fmtDateTime(plan.plannedTime) }} {{ frequencyLabel(plan.cycleCode) }}
          </li>
        </ul>
      </div>
      <template #footer>
        <el-button :loading="orders.saving.value" @click="preview">拆分预览</el-button>
        <el-button type="primary" :loading="orders.saving.value" @click="createFormal">正式开立并提交</el-button>
      </template>
    </el-dialog>
</template>
