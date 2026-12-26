<script setup lang="ts">
import type { DischargeSettlementCtx } from './dischargeSettlementContext'

const props = defineProps<{ ctx: DischargeSettlementCtx }>()
const {
  selectedEncounter, discharge, charges, account, summarySigned, openOrderCount,
  loading, saving, visibility, isReadOnly, gateIssues, settlementLabel, paymentLabel,
  summaryGateLabel, splitSummary, pendingSplitAmount, hasPendingSplit, dailyBarWidth,
  refundPendingCount, unbilledCount, payerUserId,
  completeOpen, cancelOpen,
  openInitiate, openGenerate, openSubmit, openVoid, openAdjust, goEmr, goOrders,
  fmtDateTime,
  labelOf, statusLabel, statusTone, moneyText, dischargeTypeLabel, splitMoneyText,
  chargeSplitMoneyText, chargeRowCategoryLabel, chargeSplitStatusLabel, isChargeSplitPending, canInitiateDischarge, canManageCharges, canCompleteDischarge, canCancelDischarge} = props.ctx
</script>

<template>
      <div class="summary-grid">
        <el-card shadow="never" class="summary-card">
          <div class="summary-label">已发生费用</div>
          <div class="summary-value">¥{{ moneyText(account?.occurredAmount) }}</div>
          <div class="summary-foot">{{ account?.inpatientNo ?? selectedEncounter?.inpatientNo ?? '—' }}</div>
        </el-card>
        <el-card shadow="never" class="summary-card">
          <div class="summary-label">已结算金额</div>
          <div class="summary-value">¥{{ moneyText(account?.settledAmount) }}</div>
          <div class="summary-foot">只读汇总</div>
        </el-card>
        <el-card shadow="never" class="summary-card">
          <div class="summary-label">待结清金额</div>
          <div class="summary-value">¥{{ moneyText(account?.outstandingAmount) }}</div>
          <div class="summary-foot">未结清费用 {{ unbilledCount }} 项</div>
        </el-card>
        <el-card shadow="never" class="summary-card">
          <div class="summary-label">医保类型</div>
          <div class="summary-value summary-value-text">{{ splitSummary.insuranceLabel }}</div>
          <div class="summary-foot">{{ splitSummary.insuranceType ? '按该医保类型拆分费用' : '医保类型未知，拆分按待确认处理' }}</div>
        </el-card>
        <el-card shadow="never" class="summary-card">
          <div class="summary-label">医保报销金额</div>
          <div class="summary-value">{{ splitMoneyText(splitSummary.reimbursableAmount) }}</div>
          <div class="summary-foot">{{ splitSummary.reimbursableAmount == null ? '拆分确认后显示报销金额' : (hasPendingSplit ? '已拆分部分，待确认费用未计入' : '已拆分费用报销合计') }}</div>
        </el-card>
        <el-card shadow="never" class="summary-card">
          <div class="summary-label">自付金额</div>
          <div class="summary-value">{{ splitMoneyText(splitSummary.selfPayAmount) }}</div>
          <div class="summary-foot">{{ splitSummary.selfPayAmount == null ? '拆分确认后显示自付金额' : (hasPendingSplit ? '已拆分部分，待确认费用未计入' : '已拆分费用自付合计') }}</div>
        </el-card>
        <el-card shadow="never" class="summary-card" :class="{ 'summary-card-warning': hasPendingSplit }">
          <div class="summary-label">待确认拆分金额</div>
          <div class="summary-value">{{ pendingSplitAmount == null ? '—' : `¥${moneyText(pendingSplitAmount)}` }}</div>
          <div class="summary-foot">
            {{ pendingSplitAmount == null ? '暂无费用拆分数据' : (hasPendingSplit ? (splitSummary.pendingCount > 0 ? `${splitSummary.pendingCount} 项费用拆分待确认，确认前不计入报销与自付` : '待确认费用确认前不计入报销与自付') : '费用已全部完成拆分') }}
          </div>
        </el-card>
        <el-card shadow="never" class="summary-card">
          <div class="summary-label">结算与付款状态</div>
          <div class="summary-tags">
            <el-tag :type="statusTone(account?.settlementStatus)" size="small">
              {{ statusLabel(account?.settlementStatus) }}
            </el-tag>
            <el-tag :type="statusTone(account?.payStatus)" size="small">
              {{ statusLabel(account?.payStatus) }}
            </el-tag>
          </div>
          <div class="summary-foot">缴费单 {{ account?.payOrderNo ?? '—' }} · 来源 {{ labelOf(account?.source) }}</div>
          <div class="summary-foot">最近同步 {{ fmtDateTime(account?.lastSyncedAt) }}</div>
        </el-card>
      </div>

      <el-alert
        v-if="hasPendingSplit"
        type="warning"
        show-icon
        :closable="false"
        :title="`有 ¥${moneyText(pendingSplitAmount)} 费用医保拆分待确认`"
        description="待确认费用的自付与医保报销金额尚未确定，页面以「待确认」展示，不按 0 计算；确认拆分后刷新即可看到报销与自付明细。"
      />

      <el-alert
        type="info"
        show-icon
        :closable="false"
        title="公共收银台付款指引"
        description="提交结算批次后，请患者或授权代办前往公共收银台 完成缴费。本页面仅通过 只读刷新付款状态，不会直接变更缴费结果；完成出院时由服务端重新核验实付金额与缴费单归属。"
      />

      <el-card shadow="never" class="discharge-card">
        <template #header>
          <div class="card-head">
            <span>出院门禁检查与流程操作</span>
            <el-space>
              <el-button
                v-if="canInitiateDischarge && !isReadOnly"
                type="primary"
                :disabled="!visibility.canInitiate || saving"
                @click="openInitiate"
              >
                发起出院流程
              </el-button>
              <el-button
                v-if="canCompleteDischarge && !isReadOnly"
                type="success"
                :disabled="!visibility.canComplete || gateIssues.length > 0 || saving"
                @click="completeOpen = true"
              >
                完成出院
              </el-button>
              <el-button
                v-if="canCancelDischarge && !isReadOnly"
                type="warning"
                plain
                :disabled="!visibility.canCancel || saving"
                @click="cancelOpen = true"
              >
                撤销出院与整单退费
              </el-button>
            </el-space>
          </div>
        </template>

        <el-descriptions v-if="discharge" :column="3" border size="small">
          
          <el-descriptions-item label="出院编号">{{ discharge.dischargeNo }}</el-descriptions-item>
          <el-descriptions-item label="流程状态">
            <el-tag :type="statusTone(discharge.status)" size="small">{{ statusLabel(discharge.status) }}</el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="计划出院日期">{{ discharge.plannedDischargeDate ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="出院类型">{{ dischargeTypeLabel(discharge.dischargeType) }}</el-descriptions-item>
          <el-descriptions-item label="发起人/时间">住院医师 · {{ fmtDateTime(discharge.initiatedAt) }}</el-descriptions-item>
          <el-descriptions-item label="结算批次号">{{ discharge.settlementNo ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="缴费单号">{{ discharge.payOrderNo ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="付款人账号">{{ discharge.payerUserId ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="结算金额">¥{{ moneyText(discharge.settlementAmount) }}</el-descriptions-item>
          <el-descriptions-item label="结算状态">
            <el-tag :type="statusTone(discharge.settlementStatus)" size="small">
              {{ statusLabel(discharge.settlementStatus) }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="完成时间">{{ fmtDateTime(discharge.completedAt) }}</el-descriptions-item>
          <el-descriptions-item label="撤销原因">{{ discharge.cancelReason ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="出院小结编号">{{ discharge.dischargeSummaryRecordId ?? '—' }}</el-descriptions-item>
        </el-descriptions>
        <el-empty v-else description="该患者尚未发起出院流程" :image-size="56" />

        <el-alert
          v-if="!isReadOnly && selectedEncounter && gateIssues.length > 0"
          type="warning"
          show-icon
          :closable="false"
          title="暂不能完成出院，尚缺以下事项"
          :description="gateIssues.map((issue) => issue.message).join('；')"
          style="margin-top: 14px"
        />
        <div v-if="!isReadOnly" class="gate-list">
          <div class="gate-item">
            <span class="gate-title">出院小结签字</span>
            <el-tag :type="summarySigned ? 'success' : 'warning'" size="small">
              {{ summaryGateLabel }}
            </el-tag>
            <el-button v-if="!summarySigned" link type="primary" @click="goEmr">前往电子病历处理</el-button>
          </div>
          <div class="gate-item">
            <span class="gate-title">无待校对或执行中的活动医嘱</span>
            <el-tag :type="openOrderCount === 0 ? 'success' : 'warning'" size="small">
              {{ openOrderCount === 0 ? '已满足' : `仍有 ${openOrderCount} 条未停止` }}
            </el-tag>
            <el-button v-if="openOrderCount > 0" link type="primary" @click="goOrders">前往住院医嘱 /orders 处理</el-button>
          </div>
          <div class="gate-item">
            <span class="gate-title">费用结算</span>
            <el-tag :type="unbilledCount === 0 && discharge?.settlementNo ? 'success' : 'warning'" size="small">
              {{ settlementLabel }}
            </el-tag>
            <span v-if="refundPendingCount > 0" class="meta">退款处理中 {{ refundPendingCount }} 项</span>
          </div>
          <div class="gate-item">
            <span class="gate-title">缴费</span>
            <el-tag :type="paymentLabel.startsWith('已缴费') || paymentLabel.startsWith('零费用') ? 'success' : 'warning'" size="small">
              {{ paymentLabel }}
            </el-tag>
            <span class="meta">缴费单 {{ discharge?.payOrderNo ?? account?.payOrderNo ?? '—' }}</span>
          </div>
        </div>
      </el-card>

      <el-card shadow="never" class="discharge-card">
        <template #header>
          <div class="card-head">
            <span>费用分类与日费用构成</span>
            <span class="meta">医保类型：{{ splitSummary.insuranceLabel }}</span>
          </div>
        </template>
        <div class="split-breakdown-grid">
          <div>
            <div class="split-breakdown-title">费用分类明细</div>
            <el-table :data="splitSummary.categories" empty-text="暂无费用分类">
              <el-table-column label="费用分类" min-width="110">
                <template #default="{ row }">
                  {{ row.categoryLabel }}
                  <el-tag v-if="row.hasPending" type="warning" size="small">含待确认</el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="count" label="笔数" width="64" />
              <el-table-column label="分类金额" width="110">
                <template #default="{ row }">¥{{ moneyText(row.amount) }}</template>
              </el-table-column>
              <el-table-column label="自付" width="110">
                <template #default="{ row }">{{ splitMoneyText(row.selfPayAmount) }}</template>
              </el-table-column>
              <el-table-column label="医保报销" width="110">
                <template #default="{ row }">{{ splitMoneyText(row.reimbursableAmount) }}</template>
              </el-table-column>
            </el-table>
          </div>
          <div>
            <div class="split-breakdown-title">日费用构成</div>
            <el-table :data="splitSummary.daily" empty-text="暂无日费用">
              <el-table-column prop="chargeDate" label="计费日期" width="110" />
              <el-table-column label="当日金额" min-width="130">
                <template #default="{ row }">
                  <div>¥{{ moneyText(row.amount) }}</div>
                  <div class="daily-bar-track"><div class="daily-bar" :style="{ width: dailyBarWidth(row.amount) }" /></div>
                </template>
              </el-table-column>
              <el-table-column label="自付" width="110">
                <template #default="{ row }">{{ splitMoneyText(row.selfPayAmount) }}</template>
              </el-table-column>
              <el-table-column label="医保报销" width="110">
                <template #default="{ row }">
                  {{ splitMoneyText(row.reimbursableAmount) }}
                  <el-tag v-if="row.hasPending" type="warning" size="small">含待确认</el-tag>
                </template>
              </el-table-column>
            </el-table>
          </div>
        </div>
      </el-card>

      <el-card shadow="never" class="discharge-card">
        <template #header>
          <div class="card-head">
            <span>费用明细与结算批</span>
            <el-space>
              <el-button
                v-if="canManageCharges && !isReadOnly"
                type="primary"
                plain
                :disabled="!visibility.canGenerateCharges || saving"
                @click="openGenerate"
              >
                生成/重算费用
              </el-button>
              <el-button
                v-if="canManageCharges && !isReadOnly"
                type="primary"
                :disabled="!visibility.canSubmitCharges || saving"
                @click="openSubmit"
              >
                提交结算批次
              </el-button>
            </el-space>
          </div>
        </template>

        <el-table :data="charges" v-loading="loading" empty-text="暂无费用记录">
          <el-table-column prop="chargeDate" label="计费日期" width="120" />
          <el-table-column label="费用项目" min-width="160">
            <template #default="{ row }">
              <div>{{ row.itemName }}</div>
            </template>
          </el-table-column>
          <el-table-column label="费用分类" width="100">
            <template #default="{ row }">
              <el-tag type="info" size="small">{{ chargeRowCategoryLabel(row) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="数量" width="86">
            <template #default="{ row }">{{ row.quantity }} {{ row.unit }}</template>
          </el-table-column>
          <el-table-column label="单价" width="100">
            <template #default="{ row }">¥{{ moneyText(row.unitPrice) }}</template>
          </el-table-column>
          <el-table-column label="金额" width="110">
            <template #default="{ row }">¥{{ moneyText(row.amount) }}</template>
          </el-table-column>
          <el-table-column label="自付" width="110">
            <template #default="{ row }">{{ chargeSplitMoneyText(row, 'selfPayAmount') }}</template>
          </el-table-column>
          <el-table-column label="医保报销" width="110">
            <template #default="{ row }">{{ chargeSplitMoneyText(row, 'reimbursableAmount') }}</template>
          </el-table-column>
          <el-table-column label="状态" width="120">
            <template #default="{ row }">
              <div class="charge-status-tags">
                <el-tag :type="statusTone(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
                <el-tag :type="isChargeSplitPending(row) ? 'warning' : 'success'" size="small">
                  {{ chargeSplitStatusLabel(row) }}
                </el-tag>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="结算批次" min-width="130">
            <template #default="{ row }">{{ row.settlementNo ?? '—' }}</template>
          </el-table-column>
          <el-table-column label="操作" width="150" fixed="right">
            <template #default="{ row }">
              <template v-if="visibility.canMutateCharge(row)">
                <el-button link type="primary" :disabled="saving" @click="openAdjust(row)">调整</el-button>
                <el-button link type="warning" :disabled="saving" @click="openVoid(row)">作废</el-button>
              </template>
              <span v-else class="meta">{{ isReadOnly ? '只读' : '—' }}</span>
            </template>
          </el-table-column>
        </el-table>
      </el-card>
</template>
