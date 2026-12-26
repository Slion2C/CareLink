<script setup lang="ts">
import type { BedBoardViewCtx } from '@/components/beds/bedBoardViewContext'

const props = defineProps<{ ctx: BedBoardViewCtx }>()
const {
  tempOpen,
  canApproveOverflowBed,
  tempRoomId,
  roomOptions,
  tempBedCode,
  tempReason,
  tempDailyFee,
  tempFeeHint,
  board,
  createTemp,
} = props.ctx
</script>

<template>
    <el-dialog v-model="tempOpen" class="bed-board-modal" title="临时加床" width="420px">
      <p class="hint">超过病区临时加床上限时，只有主任医师可以二次审批。</p>
      <p v-if="!canApproveOverflowBed" class="hint">当前角色不能审批超上限加床。</p>
      <el-select v-model="tempRoomId" filterable placeholder="选择病房" style="width: 100%">
        <el-option v-for="item in roomOptions" :key="item.value" :label="item.label" :value="item.value" />
      </el-select>
      <el-input v-model="tempBedCode" placeholder="床位号" maxlength="16" />
      <el-input v-model="tempReason" placeholder="加床原因" />
      <el-input-number
        v-model="tempDailyFee"
        :min="0"
        :precision="2"
        :controls="false"
        placeholder="临时床日费（元/日，可空）"
        style="width: 100%"
      />
      <p class="hint">{{ tempFeeHint }}</p>
      <template #footer>
        <el-button
          type="primary"
          :loading="board.saving.value"
          :disabled="board.saving.value"
          @click="createTemp"
        >创建</el-button>
      </template>
    </el-dialog>
</template>
