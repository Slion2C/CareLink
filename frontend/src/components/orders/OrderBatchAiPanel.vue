<script setup lang="ts">
import type { OrderManagementCtx } from '@/components/orders/orderManagementContext'

const props = defineProps<{ ctx: OrderManagementCtx }>()
const {
  batchText,
  batchParsing,
  selectedEncounter,
  parseBatch,
  batchIntent,
  batchSelected,
  batchEdits,
  isOrderDraftAction,
  FREQUENCY_OPTIONS,
  batchDraftSummary,
  batchConfirming,
  confirmBatch,
} = props.ctx
</script>

<template>
      <aside class="orders__ai">
        <h2>一段话批量开医嘱</h2>
        <p>输入一段医嘱文字，系统自动分块成多条任务，规则+AI 解析后逐条勾选确认，生成医嘱草稿。</p>
        <el-input v-model="batchText" type="textarea" :rows="5" placeholder="如：头孢曲松钠静脉滴注 Q8H 5天长期医嘱；口服阿司匹林每日一次长期医嘱；复查血常规临时医嘱" />
        <el-button type="primary" size="small" :loading="batchParsing" :disabled="!selectedEncounter || !batchText.trim()" @click="parseBatch" style="margin-top:8px">解析成任务</el-button>
        <div v-if="batchIntent" style="margin-top:12px">
          <el-checkbox-group v-model="batchSelected">
            <div v-for="a in batchIntent.actions" :key="a.actionId" class="batch-draft-card">
              <el-checkbox :value="a.actionId">{{ a.label }}</el-checkbox>
              <div class="batch-draft-segment">{{ String(a.parameters.segment || a.evidence?.[0] || '') }}</div>
              <div v-if="isOrderDraftAction(a) && batchEdits[a.actionId]" class="batch-draft-edit">
                <el-select
                  v-model="batchEdits[a.actionId].frequencyCode"
                  clearable
                  value-on-clear=""
                  placeholder="选择频次"
                  size="small"
                  style="width: 168px"
                  :disabled="!batchSelected.includes(a.actionId)"
                  aria-label="草稿频次"
                >
                  <el-option
                    v-for="option in FREQUENCY_OPTIONS"
                    :key="option.value"
                    :label="option.label"
                    :value="option.value"
                  />
                </el-select>
                <span class="batch-draft-days">
                  疗程
                  <el-input-number
                    v-model="batchEdits[a.actionId].durationDays"
                    :min="1"
                    :max="30"
                    size="small"
                    style="width: 96px"
                    :disabled="!batchSelected.includes(a.actionId)"
                    aria-label="草稿疗程天数"
                  />
                  天
                </span>
                <span class="batch-draft-price">
                  单价
                  <el-input-number
                    v-model="batchEdits[a.actionId].unitPrice"
                    :min="0"
                    :precision="2"
                    size="small"
                    style="width: 104px"
                    :disabled="!batchSelected.includes(a.actionId)"
                    aria-label="草稿单价"
                  />
                  元{{ batchEdits[a.actionId].unit ? `/${batchEdits[a.actionId].unit}` : '' }}
                  <el-tag v-if="!batchEdits[a.actionId].priceMatched && !(batchEdits[a.actionId].unitPrice > 0)" type="warning" size="small">未匹配价格，请手动填写</el-tag>
                </span>
                <div class="batch-draft-summary">{{ batchDraftSummary(batchEdits[a.actionId]) }}</div>
              </div>
            </div>
          </el-checkbox-group>
          <el-button type="success" size="small" :loading="batchConfirming" :disabled="!batchSelected.length" @click="confirmBatch">确认生成 {{ batchSelected.length }} 条医嘱草稿</el-button>
        </div>
      </aside>
</template>
