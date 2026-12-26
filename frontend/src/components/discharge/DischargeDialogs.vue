<script setup lang="ts">
import type { DischargeSettlementCtx } from './dischargeSettlementContext'

const props = defineProps<{ ctx: DischargeSettlementCtx }>()
const {
  initiateOpen, initiateForm, DISCHARGE_TYPE_OPTIONS, submitInitiate, completeOpen, completeNote,
  submitComplete, cancelOpen, cancelReason, submitCancel, generateOpen, generateForm, submitGenerate,
  submitOpen, payerUserId, payerError, submitSettlement, voidOpen, voidTarget, voidReason, submitVoid,
  adjustOpen, adjustTarget, adjustForm, submitAdjust, saving, loading, gateIssues, selectedEncounter, moneyText, charges, unbilledCount,
} = props.ctx
</script>

<template>
    <el-dialog class="discharge-modal" v-model="initiateOpen" title="发起出院流程" width="460px">
      <el-form label-width="110px">
        <el-form-item label="计划出院日期">
          <el-date-picker
            v-model="initiateForm.plannedDischargeDate"
            type="date"
            value-format="YYYY-MM-DD"
            placeholder="选择日期"
            style="width: 100%"
          />
        </el-form-item>
        <el-form-item label="出院类型">
          <el-select v-model="initiateForm.dischargeType" style="width: 100%">
            <el-option v-for="o in DISCHARGE_TYPE_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="initiateForm.dischargeType === 'PENDING_LAB'" label="随访责任人">
          <el-input v-model="initiateForm.followUpOwner" maxlength="64" placeholder="未回结果随访责任人（必填）" />
        </el-form-item>
        <el-form-item v-if="initiateForm.dischargeType === 'PENDING_LAB'" label="随访电话">
          <el-input v-model="initiateForm.followUpPhone" maxlength="32" placeholder="随访联系电话（必填）" />
        </el-form-item>
        <el-form-item v-if="initiateForm.dischargeType === 'AGAINST_ADVICE'" label="告知书签字">
          <el-input v-model="initiateForm.consentDocRef" maxlength="128" placeholder="自动离院告知书签字引用（必填）" />
        </el-form-item>
        <el-form-item label="发起原因">
          <el-input v-model="initiateForm.reason" type="textarea" :rows="3" maxlength="500" show-word-limit
            :placeholder="['DEATH', 'TRANSFER', 'AGAINST_ADVICE'].includes(initiateForm.dischargeType) ? '该类型必须填写原因' : '出院评估/说明'" />
        </el-form-item>
        <el-alert type="info" :closable="false" show-icon
          title="发起后自动停长期医嘱并生成出院护理任务，患者转为待出院状态" />
      </el-form>
      <template #footer>
        <el-button @click="initiateOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitInitiate">确认发起</el-button>
      </template>
    </el-dialog>

    <el-dialog class="discharge-modal" v-model="completeOpen" title="完成出院" width="480px">
      <el-alert
        type="warning"
        :closable="false"
        show-icon
        :title="gateIssues.length > 0
          ? `暂不能完成出院：${gateIssues.map((issue) => issue.message).join('；')}`
          : '门禁已满足，服务端将重新核对缴费实付、出院小结签字、活动医嘱与费用结算状态。'"
        style="margin-bottom: 12px"
      />
      <el-input v-model="completeNote" type="textarea" :rows="3" maxlength="500" show-word-limit placeholder="出院核对备注（可选）" />
      <template #footer>
        <el-button @click="completeOpen = false">关闭</el-button>
        <el-button type="success" :loading="saving" @click="submitComplete">确认完成出院</el-button>
      </template>
    </el-dialog>

    <el-dialog class="discharge-modal" v-model="cancelOpen" title="撤销出院与整单退费" width="500px">
      <el-alert
        type="warning"
        :closable="false"
        show-icon
        title="已支付结算单将发起整单退费；外部退款超时或费用处于「退款处理中」状态时会阻断出院，请核对原单后在本弹窗重试。"
        style="margin-bottom: 12px"
      />
      
      <el-input v-model="cancelReason" type="textarea" :rows="3" maxlength="500" show-word-limit placeholder="填写撤销原因（必填，不超过 500 字）" />
      <template #footer>
        <el-button @click="cancelOpen = false">关闭</el-button>
        <el-button type="warning" :loading="saving" @click="submitCancel">确认撤销/重试退费</el-button>
      </template>
    </el-dialog>

    <el-dialog class="discharge-modal" v-model="generateOpen" title="生成或重算住院费用" width="460px">
      <el-form label-width="110px">
        <el-form-item label="开始日期">
          <el-date-picker v-model="generateForm.fromDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="结束日期">
          <el-date-picker v-model="generateForm.toDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="重算已有">
          <el-switch v-model="generateForm.forceRecalculate" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="generateOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitGenerate">确认生成</el-button>
      </template>
    </el-dialog>

    <el-dialog class="discharge-modal" v-model="submitOpen" title="提交结算批次" width="500px">
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="付款人必须为患者本人或授权代办账号，不得为当前登录医护账号或院内医护目录账号。"
        style="margin-bottom: 12px"
      />
      <el-form label-width="110px">
        <el-form-item label="付款人账号" :error="payerError">
          <el-select
            v-model="payerUserId"
            filterable
            allow-create
            default-first-option
            placeholder="选择患者本人或录入授权代办账号"
            style="width: 100%"
          >
            <el-option
              v-if="selectedEncounter?.patientId"
              :label="`患者本人（${selectedEncounter.patientName || '患者'}）`"
              :value="String(selectedEncounter.patientId)"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="本批待结费用">
          <span>¥{{ moneyText(charges.filter((item) => item.status === 'UNBILLED').reduce((sum, item) => sum + Number(item.amount || 0), 0)) }}（{{ unbilledCount }} 项）</span>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="submitOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" :disabled="Boolean(payerError) || !payerUserId.trim()" @click="submitSettlement">
          确认提交结算批次
        </el-button>
      </template>
    </el-dialog>

    <el-dialog class="discharge-modal" v-model="voidOpen" title="作废待结算费用" width="460px">
      <div class="meta" style="margin-bottom: 8px">
        {{ voidTarget?.itemName }} · ¥{{ moneyText(voidTarget?.amount) }} · 版本 {{ voidTarget?.version }}
      </div>
      <el-input v-model="voidReason" type="textarea" :rows="3" maxlength="500" show-word-limit placeholder="填写作废原因（必填）" />
      <template #footer>
        <el-button @click="voidOpen = false">取消</el-button>
        <el-button type="warning" :loading="saving" @click="submitVoid">确认作废</el-button>
      </template>
    </el-dialog>

    <el-dialog class="discharge-modal" v-model="adjustOpen" title="调整待结算费用" width="480px">
      <div class="meta" style="margin-bottom: 8px">
        {{ adjustTarget?.itemName }} · 版本 {{ adjustTarget?.version }}
      </div>
      <el-form label-width="100px">
        <el-form-item label="数量">
          <el-input v-model="adjustForm.quantity" placeholder="正数，最多 3 位小数" />
        </el-form-item>
        <el-form-item label="单价">
          <el-input v-model="adjustForm.unitPrice" placeholder="非负，最多 2 位小数" />
        </el-form-item>
        <el-form-item label="金额">
          <el-input v-model="adjustForm.amount" placeholder="必须等于数量 × 单价（两位小数）" />
        </el-form-item>
        <el-form-item label="调整原因">
          <el-input v-model="adjustForm.reason" type="textarea" :rows="2" maxlength="500" show-word-limit placeholder="必填" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="adjustOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitAdjust">确认调整</el-button>
      </template>
    </el-dialog>
</template>
