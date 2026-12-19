<template>
  <div class="discharge-page">
    <!-- 渐进式披露步骤条 -->
    <div class="flow-stepper">
      <button
        type="button"
        class="step-chip"
        :class="{ active: !selectedRoomKey, done: !!selectedRoomKey }"
        @click="resetToRoomStep"
      >
        <span class="step-num">1</span>
        <span>选择病房</span>
        <span v-if="selectedRoom" class="step-picked mono">{{ selectedRoom.roomNo }}室</span>
      </button>
      <span class="step-arrow">›</span>
      <button
        type="button"
        class="step-chip"
        :class="{ active: !!selectedRoomKey && !selectedCase, done: !!selectedCase, disabled: !selectedRoomKey }"
        :disabled="!selectedRoomKey"
        @click="selectedCaseId = ''"
      >
        <span class="step-num">2</span>
        <span>选择患者</span>
        <span v-if="selectedCase" class="step-picked">{{ selectedCase.patientName }} · {{ selectedCase.bedCode }}</span>
      </button>
      <span class="step-arrow">›</span>
      <div class="step-chip" :class="{ active: !!selectedCase, disabled: !selectedCase }">
        <span class="step-num">3</span>
        <span>出院核验与结算</span>
      </div>
      <div class="stepper-right">
        <el-button size="small" @click="router.push('/inpatient/beds')">打开床位 CAD 平面图</el-button>
      </div>
    </div>

    <!-- 步骤 1：选择病房 -->
    <div class="section-card">
      <div class="section-title" style="flex-wrap: wrap; gap: 10px">
        <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <span>① 选择病房（联动 CAD 平面图）</span>
          <span class="badge badge-info">共 {{ roomGroups.length }} 间在院病房 · {{ patientCases.length }} 位患者</span>
        </div>
        <el-space size="small">
          <el-input
            v-model="keyword"
            size="small"
            clearable
            placeholder="搜索病房号 / 姓名 / 床号"
            style="width: 210px"
          />
          <el-button v-if="selectedRoomKey" size="small" text @click="resetToRoomStep">
            重新选择病房
          </el-button>
        </el-space>
      </div>

      <div class="section-body" style="padding-top: 10px">
        <div class="room-grid">
          <div
            v-for="room in filteredRooms"
            :key="room.key"
            class="room-card"
            :class="{ active: selectedRoomKey === room.key, dim: !!selectedRoomKey && selectedRoomKey !== room.key }"
            @click="selectRoom(room.key)"
          >
            <div class="room-top">
              <div class="room-title-row">
                <strong class="mono">{{ room.roomNo }}室</strong>
                <span class="room-ward">{{ room.wardName }}</span>
              </div>
              <span v-if="room.allDischarged" class="badge badge-neutral">已全部出院</span>
              <span v-else-if="room.hasDebt" class="badge badge-danger">含欠费预警</span>
              <span v-else-if="room.pendingCount > 0" class="badge badge-warning">待结 {{ room.pendingCount }} 人</span>
              <span v-else class="badge badge-success">已结清</span>
            </div>

            <div class="room-meta">
              <span>{{ room.roomType }} · 在院 {{ room.cases.length }} 人</span>
              <span class="room-beds mono">{{ room.cases.map((c) => c.bedCode).join(' / ') }}</span>
            </div>

            <div class="room-bottom">
              <span class="room-names">
                {{ room.cases.map((c) => c.patientName).join('、') }}
              </span>
              <el-button
                size="small"
                text
                type="primary"
                @click.stop="locateOnFloorPlan(room.cases[0].bedCode)"
              >
                定位平面图
              </el-button>
            </div>
          </div>
        </div>

        <el-empty v-if="!filteredRooms.length" description="未找到匹配的在院病房" :image-size="56" />
      </div>
    </div>

    <!-- 步骤 2：选中病房后才展开患者列表 -->
    <div v-if="selectedRoom" class="section-card">
      <div class="section-title" style="flex-wrap: wrap; gap: 10px">
        <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <span>② 选择患者 · {{ selectedRoom.roomNo }}室（{{ selectedRoom.wardName }}）</span>
          <span class="badge badge-info">该病房 {{ selectedRoom.cases.length }} 位</span>
        </div>
        <el-space size="small">
          <el-button size="small" text type="primary" @click="locateOnFloorPlan(selectedRoom.cases[0].bedCode)">
            在 CAD 平面图查看 {{ selectedRoom.roomNo }}室
          </el-button>
          <el-button size="small" text @click="resetToRoomStep">更换病房</el-button>
        </el-space>
      </div>

      <div class="section-body" style="padding-top: 10px">
        <div class="case-grid">
          <div
            v-for="c in selectedRoom.cases"
            :key="c.id"
            class="case-card"
            :class="{
              active: selectedCase?.id === c.id,
              discharged: c.discharged,
            }"
            @click="selectCase(c)"
          >
            <div class="case-top">
              <div class="case-name-row">
                <strong>{{ c.patientName }}</strong>
                <span class="badge badge-accent mono">{{ c.bedCode }}</span>
              </div>
              <span v-if="c.discharged" class="badge badge-neutral">已出院 · 消毒中</span>
              <span v-else-if="c.charges.settlementStatus === 'SETTLED'" class="badge badge-success">已结清</span>
              <span v-else-if="c.charges.debtWarning" class="badge badge-danger">欠费预警</span>
              <span v-else class="badge badge-warning">待结算</span>
            </div>

            <div class="case-meta mono">
              <span>住院号：{{ c.admissionNo }}</span>
              <span>{{ c.wardName }}</span>
            </div>
            <div class="case-diag">{{ c.diagnosis }}</div>

            <div class="case-bottom">
              <div class="case-fee mono">
                已发生 <strong>¥{{ c.charges.incurred }}</strong>
                <span v-if="c.charges.pending > 0" style="color: var(--danger); margin-left: 6px">
                  待结 ¥{{ c.charges.pending }}
                </span>
              </div>
              <el-button size="small" text type="primary" @click.stop="locateOnFloorPlan(c.bedCode)">
                定位平面图
              </el-button>
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- 未完成前置步骤时的简短引导 -->
    <div v-if="!selectedRoom" class="section-card">
      <div class="section-body">
        <el-empty
          description="请先在上方选择一间病房，再展开该病房的患者列表进行出院核验与结算"
          :image-size="68"
        />
      </div>
    </div>

    <div v-else-if="!selectedCase" class="section-card">
      <div class="section-body">
        <el-empty
          :description="`已选中 ${selectedRoom.roomNo}室，请点击上方患者卡片以展开出院核验与费用结算`"
          :image-size="64"
        />
      </div>
    </div>

    <!-- 步骤 3：已选中单个病人后的后续结算工作区 -->
    <template v-else>
      <!-- 当前选中病人提示条 + 平面图联动 -->
      <div class="selected-banner">
        <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
          <span class="badge badge-accent">当前结算对象</span>
          <strong>{{ selectedCase.patientName }}</strong>
          <span class="mono" style="font-size: 12px; color: var(--muted)">
            {{ selectedCase.bedCode }}床 · {{ selectedCase.roomNo }}室 · {{ selectedCase.admissionNo }} · {{ selectedCase.diagnosis }}
          </span>
        </div>
        <el-space size="small">
          <el-button size="small" plain type="primary" @click="locateOnFloorPlan(selectedCase.bedCode)">
            在 CAD 平面图定位该床位
          </el-button>
          <el-button size="small" text @click="selectedCaseId = ''">重选患者</el-button>
          <el-button size="small" text @click="resetToRoomStep">更换病房</el-button>
        </el-space>
      </div>

      <!-- 欠费与 DRG 提示 -->
      <el-alert
        v-if="selectedCase.charges.debtWarning && !selectedCase.discharged"
        type="warning"
        show-icon
        :closable="false"
        :title="`欠费预警：${selectedCase.patientName} 当前预交金 ¥${selectedCase.charges.prepaid} 低于已发生费用 ¥${selectedCase.charges.incurred}。急危重症抢救医嘱不受欠费阻断。`"
        style="margin-bottom: 14px"
      />

      <el-alert
        v-if="selectedCase.discharged"
        type="success"
        show-icon
        :closable="false"
        :title="`${selectedCase.patientName} 已办理「${dischargeLabel(selectedCase.dischargeType)}」，${selectedCase.bedCode} 床已同步释放并转为终末消毒态（CLEANING）。`"
        style="margin-bottom: 14px"
      >
        <template #default>
          <el-button size="small" type="primary" plain style="margin-top: 6px" @click="locateOnFloorPlan(selectedCase.bedCode)">
            前往平面图查看 {{ selectedCase.bedCode }} 床消毒态
          </el-button>
        </template>
      </el-alert>

      <!-- 多类型出院与前置闸门 -->
      <div class="section-card">
        <div class="section-title" style="flex-wrap: wrap">
          <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
            <span>多类型出院前置闸门 · {{ selectedCase.patientName }}</span>
            <el-select v-model="selectedCase.dischargeType" size="small" style="width: 195px" :disabled="selectedCase.discharged">
              <el-option label="好转出院" value="IMPROVED" />
              <el-option label="带药出院（关联处方）" value="WITH_MEDS" />
              <el-option label="有未回结果出院（随访）" value="PENDING_LAB" />
              <el-option label="自动出院 / 签字离院" value="AGAINST_ADVICE" />
              <el-option label="转院" value="TRANSFER" />
              <el-option label="死亡 / 24h死亡记录" value="DEATH" />
            </el-select>
          </div>
          <el-space size="small">
            <el-button
              v-if="selectedCase.charges.settlementStatus !== 'SETTLED' && !selectedCase.discharged"
              size="small"
              type="warning"
              plain
              @click="openCashier"
            >
              模拟收银台结算
            </el-button>
            <el-button
              type="primary"
              size="small"
              :disabled="!canDischarge || selectedCase.discharged"
              @click="handleDischarge"
            >
              {{ selectedCase.discharged ? '已完成出院与床位释放' : '办理出院并释放床位' }}
            </el-button>
          </el-space>
        </div>
        <div class="section-body">
          <div class="gate-row">
            <span class="badge" :class="selectedCase.hasSigned ? 'badge-success' : 'badge-warning'">
              {{ selectedCase.hasSigned ? '✓' : '○' }} 出院文书已主治审签
            </span>
            <span class="badge" :class="selectedCase.hasArchived ? 'badge-success' : 'badge-warning'">
              {{ selectedCase.hasArchived ? '✓' : '○' }} Tool Calling 归档完成
            </span>
            <span class="badge" :class="selectedCase.charges.settlementStatus === 'SETTLED' ? 'badge-success' : 'badge-danger'">
              {{ selectedCase.charges.settlementStatus === 'SETTLED' ? '✓ 财务已结清' : '× 待结费用 (SETTLEMENT_PENDING)' }}
            </span>
            <span v-if="selectedCase.dischargeType === 'AGAINST_ADVICE'" class="badge badge-danger">需上传《自动出院告知书》签字件</span>
            <span v-if="selectedCase.dischargeType === 'PENDING_LAB'" class="badge badge-warning">需登记未回结果随访责任人</span>
            <span v-if="selectedCase.dischargeType === 'DEATH'" class="badge badge-danger">须在死亡记录精确填写至分钟</span>
          </div>
          <p v-if="selectedCase.charges.drgHint" style="font-size: 12px; color: var(--muted); margin-top: 10px">
            {{ selectedCase.charges.drgHint }}
          </p>
        </div>
      </div>

      <div class="grid-2">
        <div class="section-card">
          <div class="section-title"><span>全病程摘要时间轴 · {{ selectedCase.patientName }}</span></div>
          <div class="section-body">
            <el-timeline>
              <el-timeline-item
                v-for="ev in selectedCase.timeline"
                :key="ev.id"
                :timestamp="ev.time"
                :type="ev.sourceStatus === 'VERIFIED' ? 'primary' : 'danger'"
              >
                <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
                  <strong>{{ ev.stage }} · {{ ev.title }}</strong>
                  <span class="badge" :class="ev.sourceStatus === 'VERIFIED' ? 'badge-success' : 'badge-warning'">
                    {{ ev.sourceStatus === 'VERIFIED' ? '已核验' : '待闭环/缺口' }}
                  </span>
                </div>
                <p style="font-size: 12px; color: var(--muted); margin-top: 3px">{{ ev.detail }}</p>
              </el-timeline-item>
            </el-timeline>
          </div>
        </div>

        <div class="section-card">
          <div class="section-title">
            <span>费用摘要与自费知情标识 · {{ selectedCase.patientName }}</span>
            <span class="mono" style="font-size: 11px; color: var(--muted)">同步：{{ selectedCase.charges.lastSyncedAt }}</span>
          </div>
          <div class="section-body">
            <div class="stat-grid" style="margin-bottom: 12px">
              <div class="stat-card" style="padding: 12px 14px">
                <span class="stat-label">预交金</span>
                <span class="stat-number" style="font-size: 20px">¥{{ selectedCase.charges.prepaid }}</span>
              </div>
              <div class="stat-card" style="padding: 12px 14px">
                <span class="stat-label">已发生费用</span>
                <span class="stat-number" style="font-size: 20px">¥{{ selectedCase.charges.incurred }}</span>
              </div>
              <div class="stat-card" style="padding: 12px 14px">
                <span class="stat-label">待结金额</span>
                <span
                  class="stat-number"
                  style="font-size: 20px"
                  :style="{ color: selectedCase.charges.pending > 0 ? 'var(--danger)' : 'var(--success)' }"
                >
                  ¥{{ selectedCase.charges.pending }}
                </span>
              </div>
            </div>
            <table class="proto-table">
              <thead>
                <tr><th>类别</th><th>项目</th><th>金额</th><th>状态</th></tr>
              </thead>
              <tbody>
                <tr v-for="i in selectedCase.charges.items" :key="i.id">
                  <td>{{ i.category }}</td>
                  <td>
                    {{ i.name }}
                    <span v-if="i.selfPay" class="badge badge-warning" style="margin-left: 4px">自费告知</span>
                  </td>
                  <td class="mono">¥{{ i.amount }}</td>
                  <td>
                    <span
                      class="badge"
                      :class="i.status === 'SUBMITTED' ? 'badge-success' : i.status === 'REFUND_PENDING' ? 'badge-danger' : 'badge-warning'"
                    >
                      {{ i.status === 'REFUND_PENDING' ? '待退费冲销 (REFUND_PENDING)' : i.status }}
                    </span>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </div>
    </template>

    <el-dialog
      v-model="cashierVisible"
      title="模拟真实收银台 · 医保预结算与多渠道收退费"
      width="560px"
      :close-on-click-modal="false"
      destroy-on-close
    >
      <template v-if="selectedCase && cashierBreakdown">
        <div class="cashier-summary">
          <div class="cs-head">
            <div>
              <strong>{{ selectedCase.patientName }}</strong>
              <span class="mono" style="margin-left: 8px; font-size: 12px; color: var(--muted)">{{ selectedCase.admissionNo }} · {{ selectedCase.bedCode }}</span>
              <span class="badge badge-info" style="margin-left: 8px">{{ cashierBreakdown.rule.label }}</span>
            </div>
            <span class="badge badge-primary">演示态 · 不扣真实资金</span>
          </div>
          <div class="cs-meta" style="color: var(--fg); background: var(--surface); border: 1px dashed var(--border); border-radius: 6px; padding: 6px 10px">
            <span>试算规则：{{ cashierBreakdown.rule.hint }}</span>
            <span class="mono">合规基数 ¥{{ cashierBreakdown.eligible.toFixed(2) }} / 自费 ¥{{ cashierBreakdown.selfPayTotal.toFixed(2) }}</span>
          </div>
          <div class="cs-grid">
            <div class="cs-item">
              <span>总费用</span>
              <strong class="mono">¥{{ cashierBreakdown.total.toFixed(2) }}</strong>
            </div>
            <div class="cs-item">
              <span>{{ cashierBreakdown.rule.fundLabel }}</span>
              <strong class="mono" :style="{ color: cashierBreakdown.fundPay > 0 ? 'var(--success)' : 'var(--muted)' }">
                -¥{{ cashierBreakdown.fundPay.toFixed(2) }}
              </strong>
            </div>
            <div class="cs-item">
              <span>个账抵扣</span>
              <strong class="mono" :style="{ color: cashierBreakdown.personalAcctPay > 0 ? 'var(--success)' : 'var(--muted)' }">
                -¥{{ cashierBreakdown.personalAcctPay.toFixed(2) }}
              </strong>
            </div>
            <div class="cs-item">
              <span>个人应付</span>
              <strong class="mono">¥{{ cashierBreakdown.patientPay.toFixed(2) }}</strong>
            </div>
            <div class="cs-item">
              <span>预交金抵扣</span>
              <strong class="mono">-¥{{ cashierBreakdown.prepaid.toFixed(2) }}</strong>
            </div>
            <div class="cs-item cs-highlight">
              <span>{{ cashierBreakdown.delta >= 0 ? '本次需补缴' : '本次应原路退费' }}</span>
              <strong
                class="mono"
                :style="{ color: cashierBreakdown.delta >= 0 ? 'var(--danger)' : 'var(--success)' }"
              >
                {{ cashierBreakdown.delta >= 0 ? `¥${cashierBreakdown.delta.toFixed(2)}` : `¥${Math.abs(cashierBreakdown.delta).toFixed(2)}` }}
              </strong>
            </div>
          </div>
          <div class="cs-meta mono">
            <span>幂等键：{{ mockIdempotencyKey }}</span>
            <span v-if="mockTradeNo">交易单号：{{ mockTradeNo }}</span>
          </div>
        </div>

        <div class="cashier-channel">
          <div class="cc-label">选择{{ cashierBreakdown.delta >= 0 ? '收款' : '退费' }}渠道</div>
          <el-radio-group v-model="payChannel" :disabled="cashierState !== 'READY'" size="small">
            <el-radio-button value="WECHAT">微信支付</el-radio-button>
            <el-radio-button value="ALIPAY">支付宝</el-radio-button>
            <el-radio-button value="POS">银联 POS</el-radio-button>
            <el-radio-button value="CASH">现金窗口</el-radio-button>
          </el-radio-group>
        </div>

        <div class="cashier-qr-box" :class="`state-${cashierState.toLowerCase()}`">
          <template v-if="cashierState === 'READY'">
            <div class="qr-mock">
              <div class="qr-grid" aria-hidden="true"></div>
              <span>{{ payChannelLabel }}</span>
            </div>
            <div class="qr-desc">
              <p><strong>1.</strong> 对应后端 <code>trialSettleInsurance</code> 已完成试算拆账。</p>
              <p><strong>2.</strong> 点击下方「创建支付单」模拟拉起扫码支付或退费指令。</p>
            </div>
          </template>
          <template v-else-if="cashierState === 'PENDING'">
            <div class="qr-mock active">
              <div class="qr-grid" aria-hidden="true"></div>
              <span>等待回调…</span>
            </div>
            <div class="qr-desc">
              <p><strong>待支付 / 退费确认中</strong>（模拟 <code>PENDING</code> 状态）。</p>
              <p>可点击「模拟回调成功」走正常异步通知，或「模拟网络超时」演示主动查单恢复。</p>
            </div>
          </template>
          <template v-else-if="cashierState === 'TIMEOUT'">
            <div class="qr-state-badge warn">!</div>
            <div class="qr-desc">
              <p><strong>网络超时 / 状态待确认（禁止引导重复扣款）</strong></p>
              <p>按安全红线，此时应携带 <code>paymentOrderNo</code> 调用 <code>queryOrderStatus</code> 主动查单恢复。</p>
            </div>
          </template>
          <template v-else-if="cashierState === 'SUCCESS'">
            <div class="qr-state-badge ok">✓</div>
            <div class="qr-desc">
              <p><strong>结算单已核销（SETTLED）</strong></p>
              <p>服务端已完成验签与金额校验，费用明细已锁定，可返回办理出院与床位释放。</p>
            </div>
          </template>
        </div>
      </template>

      <template #footer>
        <div class="cashier-footer">
          <el-button @click="cashierVisible = false">关闭</el-button>
          <el-button v-if="cashierState === 'READY'" type="primary" :loading="settling" @click="submitCashierOrder">
            创建支付单（模拟下单）
          </el-button>
          <template v-else-if="cashierState === 'PENDING'">
            <el-button type="warning" plain @click="simulateTimeout">模拟网络超时</el-button>
            <el-button type="success" :loading="settling" @click="confirmCashierCallback">模拟异步回调成功</el-button>
          </template>
          <template v-else-if="cashierState === 'TIMEOUT'">
            <el-button type="primary" :loading="settling" @click="simulateQueryRecover">主动查单恢复（queryOrderStatus）</el-button>
          </template>
          <el-button v-else type="primary" @click="cashierVisible = false">完成并返回</el-button>
        </div>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useInpatientApi } from '@/composables/useInpatient'
import { useInpatientContextStore } from '@/stores/inpatientContext'
import type { BedInfo, ChargeSummary, DischargeType, InsuranceType, TimelineEvent } from '@/types'

const api = useInpatientApi()
const route = useRoute()
const router = useRouter()
const ctx = useInpatientContextStore()

interface PatientDischargeCase {
  id: string
  bedId: string
  bedCode: string
  roomNo: string
  roomType: string
  wardName: string
  admissionNo: string
  patientName: string
  diagnosis: string
  insuranceType: InsuranceType
  dischargeType: DischargeType
  hasSigned: boolean
  hasArchived: boolean
  discharged: boolean
  charges: ChargeSummary
  timeline: TimelineEvent[]
}

interface RoomGroup {
  key: string
  roomNo: string
  roomType: string
  wardName: string
  cases: PatientDischargeCase[]
  hasDebt: boolean
  pendingCount: number
  allDischarged: boolean
}

const keyword = ref('')
const patientCases = ref<PatientDischargeCase[]>([])
const selectedRoomKey = ref('')
const selectedCaseId = ref('')

const roomGroups = computed<RoomGroup[]>(() => {
  const map = new Map<string, PatientDischargeCase[]>()
  for (const c of patientCases.value) {
    const key = `${c.wardName}::${c.roomNo}`
    const list = map.get(key) || []
    list.push(c)
    map.set(key, list)
  }
  return Array.from(map.entries())
    .sort((a, b) => a[0].localeCompare(b[0]))
    .map(([key, cases]) => ({
      key,
      roomNo: cases[0].roomNo,
      roomType: cases[0].roomType,
      wardName: cases[0].wardName,
      cases,
      hasDebt: cases.some((c) => !c.discharged && c.charges.debtWarning),
      pendingCount: cases.filter((c) => !c.discharged && c.charges.settlementStatus !== 'SETTLED').length,
      allDischarged: cases.every((c) => c.discharged),
    }))
})

const filteredRooms = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  if (!kw) return roomGroups.value
  return roomGroups.value.filter(
    (room) =>
      room.roomNo.toLowerCase().includes(kw) ||
      `${room.roomNo}室`.toLowerCase().includes(kw) ||
      room.wardName.toLowerCase().includes(kw) ||
      room.cases.some(
        (c) =>
          c.patientName.toLowerCase().includes(kw) ||
          c.bedCode.toLowerCase().includes(kw) ||
          c.admissionNo.toLowerCase().includes(kw),
      ),
  )
})

const selectedRoom = computed(() => roomGroups.value.find((r) => r.key === selectedRoomKey.value) || null)
const selectedCase = computed(() => patientCases.value.find((c) => c.id === selectedCaseId.value) || null)

const canDischarge = computed(() => {
  const c = selectedCase.value
  if (!c) return false
  return c.hasSigned && c.hasArchived && c.charges.settlementStatus === 'SETTLED'
})

function dischargeLabel(t: DischargeType) {
  return {
    IMPROVED: '好转出院',
    WITH_MEDS: '带药出院',
    PENDING_LAB: '有未回结果出院',
    AGAINST_ADVICE: '自动出院 / 签字离院',
    TRANSFER: '转院',
    DEATH: '死亡',
  }[t]
}

function selectRoom(key: string) {
  if (selectedRoomKey.value === key) return
  selectedRoomKey.value = key
  selectedCaseId.value = ''
}

function resetToRoomStep() {
  selectedRoomKey.value = ''
  selectedCaseId.value = ''
}

function selectCase(c: PatientDischargeCase) {
  selectedRoomKey.value = `${c.wardName}::${c.roomNo}`
  selectedCaseId.value = c.id
  ctx.setPatient({
    admissionNo: c.admissionNo,
    patientName: c.patientName,
    wardName: c.wardName,
    bedCode: c.bedCode,
    diagnosis: c.diagnosis,
    allergies: [],
  })
}

function locateOnFloorPlan(bedCode: string) {
  router.push({ path: '/inpatient/beds', query: { bedCode } })
}

function syncBedToFloorplanStorage(bedId: string, bedCode: string) {
  const keys = ['cloudbrain:floorplan:v1:3F', 'cloudbrain:floorplan:v1:4F']
  for (const key of keys) {
    try {
      const raw = localStorage.getItem(key)
      if (!raw) continue
      const parsed = JSON.parse(raw)
      if (!Array.isArray(parsed?.beds)) continue
      let changed = false
      for (const b of parsed.beds as BedInfo[]) {
        if (b.id === bedId || b.bedCode === bedCode) {
          b.status = 'CLEANING'
          b.patientName = undefined
          b.admissionNo = undefined
          b.note = '患者已办理出院结算，待终末消毒'
          b.lockVersion = (b.lockVersion || 1) + 1
          changed = true
        }
      }
      if (changed) localStorage.setItem(key, JSON.stringify(parsed))
    } catch {
      // 忽略本地存储异常
    }
  }
}

async function load() {
  const [summary, emrList, beds, admissions] = await Promise.all([
    api.getDischargeSummary(),
    api.getEmrDocs(),
    api.getBeds(),
    api.getAdmissions(),
  ])
  const hasSigned = emrList.some((d) => d.status === 'SIGNED' || d.status === 'ARCHIVED')
  const hasArchived = emrList.some((d) => d.status === 'ARCHIVED')

  // 合并 3F / 4F 实时占用床位（若用户已在 CAD 平面图配置并持久化，优先读取最新数据）
  const floorBeds: BedInfo[] = []
  const seenIds = new Set<string>()
  for (const key of ['cloudbrain:floorplan:v1:3F', 'cloudbrain:floorplan:v1:4F']) {
    try {
      const raw = localStorage.getItem(key)
      if (!raw) continue
      const parsed = JSON.parse(raw)
      if (Array.isArray(parsed?.beds)) {
        for (const b of parsed.beds as BedInfo[]) {
          if (!seenIds.has(b.id)) {
            seenIds.add(b.id)
            floorBeds.push(b)
          }
        }
      }
    } catch {
      // 忽略异常
    }
  }
  if (!floorBeds.length) {
    floorBeds.push(...beds)
  }

  const occupied = floorBeds.filter((b) => b.status === 'OCCUPIED' && b.patientName)
  const cases: PatientDischargeCase[] = occupied.map((bed, idx) => {
    const adm = admissions.find((a) => a.admissionNo === bed.admissionNo)
    const isPrimary = idx === 0
    const clonedCharges: ChargeSummary = isPrimary
      ? JSON.parse(JSON.stringify(summary.charges))
      : {
          prepaid: 3000,
          incurred: 2480,
          pending: 0,
          settlementStatus: 'PENDING',
          debtWarning: false,
          lastSyncedAt: summary.charges.lastSyncedAt,
          drgHint: 'DRG 预估分组：ES25（呼吸系统感染/炎症，未超标）',
          items: [
            { id: `chg-${bed.id}-1`, category: '床位费', name: `${bed.roomType}床位费 × 4日`, amount: bed.dailyFee * 4, selfPay: false, status: 'SUBMITTED' },
            { id: `chg-${bed.id}-2`, category: '护理费', name: 'Ⅱ级护理 × 4日', amount: 320, selfPay: false, status: 'SUBMITTED' },
            { id: `chg-${bed.id}-3`, category: '检验检查', name: '血常规 + 胸部CT平扫', amount: 880, selfPay: false, status: 'SUBMITTED' },
            { id: `chg-${bed.id}-4`, category: '药品费', name: '吸入用布地奈德混悬液', amount: 420, selfPay: false, status: 'PENDING' },
          ],
        }

    const clonedTimeline: TimelineEvent[] = isPrimary
      ? summary.timeline
      : [
          { id: `tl-${bed.id}-1`, time: '2026-12-15 10:20', stage: '入科', title: '办理住院入科', detail: `入住 ${bed.roomNo}室 ${bed.bedCode}床`, sourceStatus: 'VERIFIED' },
          { id: `tl-${bed.id}-2`, time: '2026-12-17 09:00', stage: '病程', title: '主治医师查房记录', detail: '症状明显缓解，计划近日办理出院', sourceStatus: 'VERIFIED' },
          { id: `tl-${bed.id}-3`, time: '2026-12-19 14:10', stage: '出院准备', title: '待确认出院结算与带药处方', detail: '财务结清后即可释放床位转终末消毒', sourceStatus: 'PENDING' },
        ]

    return {
      id: bed.id,
      bedId: bed.id,
      bedCode: bed.bedCode,
      roomNo: bed.roomNo,
      roomType: bed.roomType || '普通病房',
      wardName: bed.wardName,
      admissionNo: bed.admissionNo || `IP20261219${String(100 + idx)}`,
      patientName: bed.patientName || '未命名患者',
      diagnosis: adm?.diagnosis || '呼吸内科在院观察',
      insuranceType: adm?.insuranceType || 'SELF_PAY',
      dischargeType: 'IMPROVED',
      hasSigned: isPrimary ? hasSigned : true,
      hasArchived: isPrimary ? hasArchived : true,
      discharged: false,
      charges: clonedCharges,
      timeline: clonedTimeline,
    }
  })

  patientCases.value = cases

  // 若从平面图床位抽屉带 bedCode 或 admissionNo 跳转过来，自动选中对应病房与患者
  const qBed = typeof route.query.bedCode === 'string' ? route.query.bedCode : ''
  const qAdm = typeof route.params.admissionNo === 'string' ? route.params.admissionNo : ''
  if (qBed) {
    const match = cases.find((c) => c.bedCode === qBed)
    if (match) selectCase(match)
  } else if (qAdm && route.query.from === 'bed') {
    const match = cases.find((c) => c.admissionNo === qAdm)
    if (match) selectCase(match)
  }
}

type PayChannel = 'WECHAT' | 'ALIPAY' | 'POS' | 'CASH'
type CashierState = 'READY' | 'PENDING' | 'TIMEOUT' | 'SUCCESS'

const cashierVisible = ref(false)
const payChannel = ref<PayChannel>('WECHAT')
const cashierState = ref<CashierState>('READY')
const mockTradeNo = ref('')
const mockIdempotencyKey = ref('')
const settling = ref(false)

const payChannelLabel = computed(() => {
  const map: Record<PayChannel, string> = {
    WECHAT: '微信扫码',
    ALIPAY: '支付宝扫码',
    POS: '银联 POS',
    CASH: '现金收讫',
  }
  return map[payChannel.value]
})

interface InsuranceTrialRule {
  label: string
  fundLabel: string
  fundRate: number
  acctRate: number
  acctCap: number
  hint: string
}

const INSURANCE_TRIAL_RULES: Record<InsuranceType, InsuranceTrialRule> = {
  EMPLOYEE_MI: {
    label: '职工医保',
    fundLabel: '医保统筹报销',
    fundRate: 0.8,
    acctRate: 0.12,
    acctCap: 800,
    hint: '合规项目 80% 统筹 + 个账 12%（上限 ¥800）',
  },
  RESIDENT_MI: {
    label: '居民医保',
    fundLabel: '医保统筹报销',
    fundRate: 0.6,
    acctRate: 0,
    acctCap: 0,
    hint: '合规项目 60% 统筹，无个人账户抵扣',
  },
  SELF_PAY: {
    label: '自费',
    fundLabel: '医保报销',
    fundRate: 0,
    acctRate: 0,
    acctCap: 0,
    hint: '全自费结算，无统筹与个账报销',
  },
  COMMERCIAL: {
    label: '商业保险',
    fundLabel: '商保直赔',
    fundRate: 0.7,
    acctRate: 0,
    acctCap: 0,
    hint: '合规项目按 70% 商保赔付估算，无医保个账抵扣',
  },
  CROSS_PROVINCE: {
    label: '异地医保',
    fundLabel: '异地统筹报销',
    fundRate: 0.55,
    acctRate: 0.1,
    acctCap: 500,
    hint: '异地直接结算 55% 统筹 + 个账 10%（上限 ¥500）',
  },
}

const cashierBreakdown = computed(() => {
  const c = selectedCase.value
  if (!c) return null
  const rule = INSURANCE_TRIAL_RULES[c.insuranceType] || INSURANCE_TRIAL_RULES.SELF_PAY
  const total = c.charges.incurred
  const selfPayTotal = c.charges.items
    .filter((i) => i.selfPay)
    .reduce((sum, i) => sum + i.amount, 0)
  const eligible = Math.max(0, total - selfPayTotal)
  const fundPay = Math.round(eligible * rule.fundRate * 100) / 100
  const personalAcctPay =
    rule.acctRate > 0 ? Math.round(Math.min(eligible * rule.acctRate, rule.acctCap) * 100) / 100 : 0
  const patientPay = Math.max(0, Math.round((total - fundPay - personalAcctPay) * 100) / 100)
  const prepaid = c.charges.prepaid
  const delta = Math.round((patientPay - prepaid) * 100) / 100
  return { rule, total, selfPayTotal, eligible, fundPay, personalAcctPay, patientPay, prepaid, delta }
})

function openCashier() {
  const c = selectedCase.value
  if (!c) return
  cashierState.value = 'READY'
  mockTradeNo.value = ''
  mockIdempotencyKey.value = `IDEM-${c.admissionNo}-${Date.now().toString(36).toUpperCase()}`
  cashierVisible.value = true
}

function submitCashierOrder() {
  const c = selectedCase.value
  if (!c) return
  settling.value = true
  window.setTimeout(() => {
    mockTradeNo.value = `PAY${Date.now().toString().slice(-10)}`
    cashierState.value = 'PENDING'
    settling.value = false
    ElMessage.info(`已模拟创建${payChannelLabel.value}结算单（${mockTradeNo.value}）`)
  }, 350)
}

function simulateTimeout() {
  cashierState.value = 'TIMEOUT'
  ElMessage.warning('模拟网络超时：请勿重复扣款，点击主动查单恢复')
}

async function applySettledToCase() {
  const c = selectedCase.value
  if (!c) return
  if (c.id === patientCases.value[0]?.id) {
    c.charges = await api.settleMock()
  } else {
    c.charges.settlementStatus = 'SETTLED'
    c.charges.pending = 0
    c.charges.debtWarning = false
    c.charges.items.forEach((i) => {
      i.status = 'SUBMITTED'
    })
  }
}

async function simulateQueryRecover() {
  settling.value = true
  await new Promise((resolve) => window.setTimeout(resolve, 450))
  await applySettledToCase()
  cashierState.value = 'SUCCESS'
  settling.value = false
  ElMessage.success(`主动查单确认成功：${mockTradeNo.value} 已核销（SETTLED）`)
}

async function confirmCashierCallback() {
  const c = selectedCase.value
  if (!c) return
  settling.value = true
  await new Promise((resolve) => window.setTimeout(resolve, 350))
  await applySettledToCase()
  cashierState.value = 'SUCCESS'
  settling.value = false
  ElMessage.success(`已收到模拟异步回调，${c.patientName} 财务已结清（SETTLED）`)
}

function handleDischarge() {
  const c = selectedCase.value
  if (!c) return
  c.discharged = true
  syncBedToFloorplanStorage(c.bedId, c.bedCode)
  ElMessage.success(`已为 ${c.patientName} 办理「${dischargeLabel(c.dischargeType)}」，${c.bedCode} 床已释放并转终末消毒（CLEANING）`)
}

onMounted(load)
</script>

<style scoped>
.discharge-page { display: flex; flex-direction: column; gap: 14px; }

.flow-stepper {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 10px 14px;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 10px;
}
.step-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 5px 11px;
  border-radius: 999px;
  border: 1px solid var(--border);
  background: var(--bg);
  color: var(--muted);
  font-size: 12.5px;
  cursor: pointer;
  transition: all 0.15s ease;
}
.step-chip.active {
  border-color: var(--accent);
  background: color-mix(in oklch, var(--accent-soft) 70%, var(--surface));
  color: var(--accent-text);
  font-weight: 600;
}
.step-chip.done {
  border-color: color-mix(in oklch, var(--accent) 45%, var(--border));
  color: var(--fg);
}
.step-chip.disabled {
  cursor: not-allowed;
  opacity: 0.55;
}
.step-num {
  width: 18px;
  height: 18px;
  border-radius: 50%;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 11px;
  font-weight: 700;
  background: var(--border);
  color: var(--fg);
}
.step-chip.active .step-num,
.step-chip.done .step-num {
  background: var(--accent);
  color: #fff;
}
.step-picked {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--surface);
  color: var(--accent-text);
  border: 1px solid color-mix(in oklch, var(--accent) 28%, var(--border));
}
.step-arrow { color: var(--muted); font-size: 15px; user-select: none; }
.stepper-right { margin-left: auto; }

.room-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(260px, 1fr));
  gap: 12px;
}
.room-card {
  border: 1.5px solid var(--border);
  border-radius: 10px;
  padding: 12px 14px;
  background: var(--surface);
  cursor: pointer;
  transition: all 0.16s ease;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.room-card:hover {
  border-color: color-mix(in oklch, var(--accent) 55%, var(--border));
  box-shadow: var(--shadow-sm);
}
.room-card.active {
  border-color: var(--accent);
  background: color-mix(in oklch, var(--accent-soft) 50%, var(--surface));
  box-shadow: 0 0 0 2px color-mix(in oklch, var(--accent) 18%, transparent);
}
.room-card.dim {
  opacity: 0.78;
}
.room-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.room-title-row { display: flex; align-items: baseline; gap: 8px; }
.room-title-row strong { font-size: 15px; color: var(--fg); }
.room-ward { font-size: 11.5px; color: var(--muted); }
.room-meta { display: flex; justify-content: space-between; font-size: 11.5px; color: var(--muted); gap: 8px; }
.room-beds { color: var(--fg); }
.room-bottom {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-top: 2px;
  padding-top: 6px;
  border-top: 1px dashed var(--border);
}
.room-names { font-size: 12.5px; color: var(--fg); }

.case-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(280px, 1fr));
  gap: 12px;
}
.case-card {
  border: 1.5px solid var(--border);
  border-radius: 10px;
  padding: 12px 14px;
  background: var(--surface);
  cursor: pointer;
  transition: all 0.16s ease;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.case-card:hover {
  border-color: color-mix(in oklch, var(--accent) 55%, var(--border));
  box-shadow: var(--shadow-sm);
}
.case-card.active {
  border-color: var(--accent);
  background: color-mix(in oklch, var(--accent-soft) 50%, var(--surface));
  box-shadow: 0 0 0 2px color-mix(in oklch, var(--accent) 18%, transparent);
}
.case-card.discharged {
  opacity: 0.72;
  background: var(--bg);
}
.case-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.case-name-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.case-meta { display: flex; justify-content: space-between; font-size: 11px; color: var(--muted); gap: 8px; flex-wrap: wrap; }
.case-diag { font-size: 12.5px; color: var(--fg); line-height: 1.4; }
.case-bottom { display: flex; justify-content: space-between; align-items: center; margin-top: 2px; padding-top: 6px; border-top: 1px dashed var(--border); }
.case-fee { font-size: 11.5px; color: var(--muted); }
.case-fee strong { color: var(--fg); }

.selected-banner {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  padding: 10px 16px;
  border-radius: 10px;
  border: 1px solid color-mix(in oklch, var(--accent) 35%, var(--border));
  background: color-mix(in oklch, var(--accent-soft) 45%, var(--surface));
}
.gate-row { display: flex; flex-wrap: wrap; gap: 10px; }

.cashier-summary {
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--bg);
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.cs-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.cs-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
}
.cs-item {
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--surface);
  border: 1px solid var(--border);
  display: flex;
  flex-direction: column;
  gap: 2px;
  font-size: 12px;
  color: var(--muted);
}
.cs-item strong {
  font-size: 14px;
  color: var(--fg);
}
.cs-item.cs-highlight {
  border-color: color-mix(in oklch, var(--accent) 45%, var(--border));
  background: color-mix(in oklch, var(--accent-soft) 45%, var(--surface));
}
.cs-meta {
  display: flex;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 11px;
  color: var(--muted);
}
.cashier-channel {
  margin-top: 14px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}
.cc-label {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--fg);
}
.cashier-qr-box {
  margin-top: 14px;
  padding: 14px;
  border-radius: 10px;
  border: 1.5px dashed var(--border);
  display: flex;
  align-items: center;
  gap: 14px;
  background: var(--surface);
}
.cashier-qr-box.state-pending {
  border-color: color-mix(in oklch, var(--accent) 55%, var(--border));
  background: color-mix(in oklch, var(--accent-soft) 30%, var(--surface));
}
.cashier-qr-box.state-timeout {
  border-color: color-mix(in oklch, var(--warning, #d97706) 60%, var(--border));
  background: color-mix(in oklch, var(--warning, #d97706) 10%, var(--surface));
}
.cashier-qr-box.state-success {
  border-style: solid;
  border-color: color-mix(in oklch, var(--success) 60%, var(--border));
  background: color-mix(in oklch, var(--success) 10%, var(--surface));
}
.qr-mock {
  width: 88px;
  height: 88px;
  flex-shrink: 0;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: var(--surface);
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 4px;
  font-size: 10.5px;
  color: var(--muted);
}
.qr-mock.active {
  border-color: var(--accent);
  color: var(--accent);
}
.qr-grid {
  width: 52px;
  height: 52px;
  border-radius: 4px;
  background-image:
    linear-gradient(90deg, var(--fg) 50%, transparent 50%),
    linear-gradient(var(--fg) 50%, transparent 50%);
  background-size: 10px 10px;
  opacity: 0.22;
}
.qr-state-badge {
  width: 52px;
  height: 52px;
  flex-shrink: 0;
  border-radius: 999px;
  display: grid;
  place-items: center;
  font-size: 24px;
  font-weight: 700;
  color: #fff;
}
.qr-state-badge.warn { background: var(--warning, #d97706); }
.qr-state-badge.ok { background: var(--success); }
.qr-desc {
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--fg);
}
.qr-desc p { margin: 0 0 4px; }
.qr-desc p:last-child { margin-bottom: 0; }
.cashier-footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  flex-wrap: wrap;
}
</style>
