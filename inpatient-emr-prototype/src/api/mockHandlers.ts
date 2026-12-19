import {
  initialAdminConfigs,
  initialAdmissions,
  initialBeds,
  initialChargeSummary,
  initialCriticalValues,
  initialEmrDocs,
  initialOrders,
  initialTasks,
  initialTimeline,
  initialToolLogs,
  initialVersions,
} from '@/mock/inpatientData'
import type {
  AdmissionRecord,
  BedCandidate,
  BedInfo,
  EmrDocument,
  IntentAction,
  NursingTaskStatus,
  ToolCallLog,
} from '@/types'

const delay = (ms = 220) => new Promise((resolve) => setTimeout(resolve, ms))

const db = {
  admissions: structuredClone(initialAdmissions),
  beds: structuredClone(initialBeds),
  orders: structuredClone(initialOrders),
  tasks: structuredClone(initialTasks),
  emrDocs: structuredClone(initialEmrDocs),
  versions: structuredClone(initialVersions),
  toolLogs: structuredClone(initialToolLogs),
  charges: structuredClone(initialChargeSummary),
  timeline: structuredClone(initialTimeline),
  adminConfigs: structuredClone(initialAdminConfigs),
  criticalValues: structuredClone(initialCriticalValues),
}

export type MockHandler = (body?: any, query?: Record<string, string>) => Promise<any>

export const mockHandlers: Record<string, MockHandler> = {
  'GET /critical-values': async () => {
    await delay(100)
    return structuredClone(db.criticalValues)
  },
  'POST /critical-values/ack': async (body: { id: string; actionNote: string; handler: string }) => {
    await delay(250)
    const cv = db.criticalValues.find((c) => c.id === body.id)
    if (!cv) throw new Error('危急值记录不存在')
    cv.status = 'CLOSED'
    cv.actionNote = body.actionNote
    cv.handledBy = body.handler
    cv.handledAt = new Date().toLocaleString('zh-CN', { hour12: false }).slice(0, 16)
    // 联动写入首次病程记录草稿
    const first = db.emrDocs.find((d) => d.docType === 'FIRST_COURSE')
    if (first) {
      const target = first.sections[first.sections.length - 1]
      target.content += `\n【危急值处置 ${cv.handledAt}】${cv.itemName} ${cv.valueText}，由 ${cv.handledBy} 签收处置：${cv.actionNote}`
      first.updatedAt = cv.handledAt
    }
    return structuredClone(cv)
  },

  'GET /admissions': async () => {
    await delay(150)
    return structuredClone(db.admissions)
  },
  'POST /admissions': async (body: Partial<AdmissionRecord>) => {
    await delay(240)
    const item: AdmissionRecord = {
      id: `adm-${Date.now()}`,
      admissionNo: body.greenChannel ? `IP-GRN-${String(Math.floor(100 + Math.random() * 800))}` : null,
      patientId: `P${Math.floor(10100 + Math.random() * 800)}`,
      patientName: body.patientName || (body.greenChannel ? '无名氏（急诊绿通）' : '新患者'),
      gender: body.gender || '男',
      age: body.age || 50,
      department: body.department || '呼吸与危重症医学科',
      wardName: '呼吸三病区',
      bedCode: null,
      diagnosis: body.diagnosis || '待明确诊断',
      allergies: body.allergies || [],
      priority: body.greenChannel ? 'CRITICAL' : body.priority || 'ROUTINE',
      nursingLevel: body.greenChannel ? 'I级' : body.nursingLevel || 'II级',
      isolationLevel: body.isolationLevel || '无',
      severity: body.greenChannel ? 'CRITICAL' : 'STABLE',
      status: body.greenChannel ? 'WAIT_BED' : 'SUBMITTED',
      attendingDoctor: '张明远',
      submittedAt: new Date().toLocaleString('zh-CN', { hour12: false }).slice(0, 16),
      admittedAt: null,
      sourceVisit: body.greenChannel ? 'EM-GREEN（急诊绿色通道）' : 'OP20261219NEW（呼吸门诊）',
      greenChannel: Boolean(body.greenChannel),
      missingInfoFlag: Boolean(body.greenChannel),
    }
    db.admissions.unshift(item)
    return structuredClone(item)
  },
  'POST /admissions/accept': async (body: { id: string; idempotencyKey: string }) => {
    await delay(360)
    const target = db.admissions.find((a) => a.id === body.id)
    if (!target) throw new Error('未找到对应住院申请')
    if (target.admissionNo) return { duplicated: true, record: structuredClone(target) }
    target.admissionNo = `IP20261219${String(db.admissions.length + 10).padStart(3, '0')}`
    target.idempotencyKey = body.idempotencyKey
    target.status = 'ACCEPTED'
    return { duplicated: false, record: structuredClone(target) }
  },

  'GET /beds': async () => {
    await delay(140)
    return structuredClone(db.beds)
  },
  'POST /beds/recommend': async (body: { gender?: string; isolationLevel?: string }) => {
    await delay(650)
    const available = db.beds.filter((b) => b.status === 'AVAILABLE')
    const candidates: BedCandidate[] = available
      .filter((b) => b.genderLimit === '不限' || !body.gender || b.genderLimit === body.gender)
      .filter((b) => !body.isolationLevel || body.isolationLevel === '无' || b.isolationLevel === body.isolationLevel)
      .map((b, i) => ({
        bedId: b.id,
        bedCode: b.bedCode,
        wardName: b.wardName,
        roomType: b.roomType,
        dailyFee: b.dailyFee,
        score: i === 0 ? 94 : 86 - i * 4,
        hardConstraintsPassed: true,
        lockVersion: b.lockVersion,
        reasons: [
          `性别限制硬约束通过（${b.genderLimit}）`,
          `隔离级别硬约束通过（${b.isolationLevel}）`,
          b.roomType === '双人间' ? '护理动线近且日费用适中' : '经济型房型偏好',
        ],
      }))
    return candidates
  },
  'POST /beds/reserve': async (body: { bedId: string; patientName: string; admissionNo?: string; expectedVersion?: number; simulateConflict?: boolean }) => {
    await delay(280)
    const bed = db.beds.find((b) => b.id === body.bedId)
    if (!bed || bed.status !== 'AVAILABLE') throw new Error('床位已被占用或处于消毒中')
    if (body.simulateConflict) {
      bed.lockVersion += 1
      bed.status = 'RESERVED'
      bed.patientName = '并发占床（他科急诊）'
      bed.reserveExpireMinutes = 29
      throw new Error(`乐观锁冲突：${bed.bedCode} 床刚被他人预留（version ${bed.lockVersion - 1} → ${bed.lockVersion}），已自动刷新看板，请重新选择`)
    }
    bed.status = 'RESERVED'
    bed.lockVersion += 1
    bed.reserveExpireMinutes = 30
    bed.patientName = body.patientName
    bed.admissionNo = body.admissionNo
    bed.note = '护士长已确认预留（30分钟内到院）'
    return structuredClone(bed)
  },
  'POST /beds/release': async (body: { bedId: string }) => {
    await delay(200)
    const bed = db.beds.find((b) => b.id === body.bedId)
    if (!bed) throw new Error('床位不存在')
    bed.status = 'AVAILABLE'
    bed.patientName = undefined
    bed.admissionNo = undefined
    bed.reserveExpireMinutes = undefined
    bed.lockVersion += 1
    bed.note = '预留已释放，恢复空床可用'
    return structuredClone(bed)
  },
  'POST /beds/transfer': async (body: { fromBedId: string; toBedId: string }) => {
    await delay(300)
    const from = db.beds.find((b) => b.id === body.fromBedId)
    const to = db.beds.find((b) => b.id === body.toBedId)
    if (!from || !to || to.status !== 'AVAILABLE') throw new Error('目标床位不可用')
    to.status = 'OCCUPIED'
    to.patientName = from.patientName
    to.admissionNo = from.admissionNo
    to.note = `由 ${from.bedCode} 转入`
    to.lockVersion += 1
    from.status = 'CLEANING'
    from.patientName = undefined
    from.admissionNo = undefined
    from.note = '患者转床后，终末消毒中'
    from.lockVersion += 1
    return { from: structuredClone(from), to: structuredClone(to) }
  },
  'POST /beds/extra': async (body: {
    roomNo: string
    reason: string
    dailyFee: number
    approvalLevel?: 'HEAD_NURSE' | 'SECONDARY_REVIEW'
    secondaryApprovedBy?: string
  }) => {
    await delay(280)
    const EXTRA_BED_CAP = 2
    const currentExtraCount = db.beds.filter((b) => b.bedType === 'EXTRA').length
    const requiresSecondary = currentExtraCount >= EXTRA_BED_CAP
    if (requiresSecondary && (body.approvalLevel !== 'SECONDARY_REVIEW' || !body.secondaryApprovedBy?.trim())) {
      throw new Error(`当前临时加床已达病区上限（${EXTRA_BED_CAP} 张），必须由科主任/主任医师（CHIEF）完成二次审批（SECONDARY_REVIEW）`)
    }
    const auditTag = requiresSecondary
      ? `审批级别：SECONDARY_REVIEW（二次审批人：${body.secondaryApprovedBy!.trim()}）`
      : '审批级别：HEAD_NURSE（常规临时加床）'
    const extra: BedInfo = {
      id: `b-extra-${Date.now()}`,
      wardName: '呼吸三病区',
      roomNo: body.roomNo || '301',
      bedCode: `加-${currentExtraCount + 1}`,
      bedType: 'EXTRA',
      roomType: '双人间',
      genderLimit: '不限',
      isolationLevel: '无',
      dailyFee: body.dailyFee || 60,
      status: 'RESERVED',
      lockVersion: 1,
      reserveExpireMinutes: 30,
      patientName: '加床待入科',
      note: `${auditTag} · 原因：${body.reason}`,
    }
    db.beds.push(extra)
    return structuredClone(extra)
  },

  'GET /orders': async (_body, query) => {
    await delay(140)
    const admNo = query?.admissionNo
    return structuredClone(admNo ? db.orders.filter((o) => o.admissionNo === admNo) : db.orders)
  },
  'POST /ai/parse-intent': async (body: { text: string }) => {
    await delay(850)
    const actions: IntentAction[] = [
      {
        id: `act-${Date.now()}-1`,
        actionType: 'ORDER_DRAFT',
        title: '左氧氟沙星氯化钠注射液 0.5g qd 静滴（5天）',
        detail: '长期药品医嘱草稿 · 提交后需经护士站校对再执行',
        basis: `依据输入意图「${body.text.slice(0, 24)}」及 CAP 路径 v2.1`,
        confidence: 0.91,
        warnings: ['已避开青霉素过敏史；护士校对通过前不生成执行任务'],
        selected: true,
        status: 'PENDING',
      },
      {
        id: `act-${Date.now()}-2`,
        actionType: 'ORDER_DRAFT',
        title: '急查电解质（含血钾）+ 心电图床旁监测',
        detail: '临时医嘱草稿 · 结合危急值处置推荐',
        basis: '高钾血症安全闭环推荐项',
        confidence: 0.94,
        warnings: [],
        selected: true,
        status: 'PENDING',
      },
    ]
    return actions
  },
  'POST /orders/confirm': async (body: { admissionNo: string; actions: IntentAction[] }) => {
    await delay(260)
    const created = body.actions
      .filter((a) => a.selected && a.actionType === 'ORDER_DRAFT')
      .map((a, idx) => {
        const isLong = a.title.includes('qd')
        const order = {
          id: `ord-${Date.now()}-${idx}`,
          admissionNo: body.admissionNo,
          orderType: (isLong ? 'LONG' : 'STAT') as 'LONG' | 'STAT',
          category: (isLong ? '药品' : '检验') as '药品' | '检验',
          content: a.title,
          dosageFreq: isLong ? 'qd × 5天' : 'st',
          startTime: new Date().toLocaleString('zh-CN', { hour12: false }).slice(0, 16),
          days: isLong ? 5 : 1,
          status: 'PENDING_VERIFY' as const,
          source: 'AI_INTENT' as const,
          dailyPlanCount: isLong ? 5 : 1,
          executedCount: 0,
          remainingCount: isLong ? 5 : 1,
        }
        db.orders.unshift(order)
        return order
      })
    return created
  },
  'POST /orders/verify': async (body: { id: string; approve: boolean; rejectReason?: string }) => {
    await delay(220)
    const ord = db.orders.find((o) => o.id === body.id)
    if (!ord) throw new Error('医嘱不存在')
    if (body.approve) {
      if (ord.skinTestRequired && ord.skinTestResult !== 'NEGATIVE') {
        throw new Error('皮试结果未回传或为阳性，系统已硬阻断校对放行')
      }
      ord.status = 'ACTIVE'
      ord.rejectReason = undefined
      db.tasks.unshift({
        id: `nt-${Date.now()}`,
        admissionNo: ord.admissionNo,
        patientName: '王建国',
        bedCode: '03-12',
        wardName: '呼吸三病区',
        shift: '白班',
        taskType: ord.category === '检验' ? '采血' : '给药',
        title: `${ord.content}（护士校对已放行）`,
        plannedTime: '2026-12-19 15:00',
        assignee: '周雨桐',
        status: 'PENDING',
        points: ord.highRisk ? 6 : 3,
        highRisk: ord.highRisk,
      })
    } else {
      ord.status = 'RETURNED'
      ord.rejectReason = body.rejectReason || '护士校对驳回：请医生复核剂量与过敏史'
    }
    return structuredClone(ord)
  },
  'POST /orders/stop': async (body: { id: string }) => {
    await delay(200)
    const ord = db.orders.find((o) => o.id === body.id)
    if (!ord) throw new Error('医嘱不存在')
    ord.status = 'STOPPED'
    if (ord.orderType === 'LONG' && ord.remainingCount > 0) {
      const unitRefundMap: Record<string, number> = {
        药品: 80,
        治疗: 60,
        护理: 40,
        检验: 50,
        检查: 120,
      }
      const unitPrice = unitRefundMap[ord.category] ?? 50
      const qty = ord.remainingCount
      db.charges.items.unshift({
        id: `chg-refund-${Date.now()}`,
        category: ord.category,
        name: `【停嘱待退费】${ord.content}（未执行 ${qty} 次）`,
        qty,
        unitPrice,
        amount: -(qty * unitPrice),
        selfPay: false,
        status: 'REFUND_PENDING',
      })
      db.charges.lastSyncedAt = new Date().toLocaleString('zh-CN', { hour12: false }).slice(0, 16)
    }
    return structuredClone(ord)
  },

  'GET /nursing/tasks': async () => {
    await delay(140)
    return structuredClone(db.tasks)
  },
  'POST /nursing/tasks/update': async (body: { id: string; status: NursingTaskStatus; resultNote?: string; doubleCheckBy?: string }) => {
    await delay(200)
    const task = db.tasks.find((t) => t.id === body.id)
    if (!task) throw new Error('任务不存在')
    if (task.highRisk && body.status === 'COMPLETED' && !body.doubleCheckBy) {
      throw new Error('高危药品执行必须完成双人核对签名')
    }
    task.status = body.status
    if (body.resultNote !== undefined) task.resultNote = body.resultNote
    if (body.doubleCheckBy) task.doubleCheckBy = body.doubleCheckBy
    return structuredClone(task)
  },

  'GET /emr/docs': async () => {
    await delay(140)
    return structuredClone(db.emrDocs)
  },
  'POST /emr/save': async (body: EmrDocument) => {
    await delay(220)
    const idx = db.emrDocs.findIndex((d) => d.id === body.id)
    const nextVersion = idx >= 0 ? db.emrDocs[idx].version + 1 : 1
    const updated: EmrDocument = {
      ...structuredClone(body),
      version: nextVersion,
      updatedAt: new Date().toLocaleString('zh-CN', { hour12: false }).slice(0, 16),
      updatedBy: '张明远',
    }
    const missingReq = updated.sections.filter((s) => s.required && !s.content.trim())
    const unresolvedConflict = (updated.conflicts || []).filter((c) => !c.resolved)
    updated.evidence = {
      ...updated.evidence,
      gate: missingReq.length || unresolvedConflict.length ? 'BLOCKED' : 'READY_FOR_REVIEW',
      reasonCodes: [
        ...(missingReq.length ? ['MISSING_INFORMATION'] : []),
        ...(unresolvedConflict.length ? ['SOURCE_CONFLICT'] : []),
      ],
    }
    if (idx >= 0) db.emrDocs[idx] = updated
    return structuredClone(updated)
  },
  'POST /emr/submit-review': async (body: { id: string }) => {
    await delay(200)
    const doc = db.emrDocs.find((d) => d.id === body.id)
    if (!doc) throw new Error('病历不存在')
    if (doc.evidence.gate === 'BLOCKED') throw new Error('存在未解决的必填缺失或跨源冲突，禁止提交审签')
    doc.reviewStage = 'ATTENDING_REVIEW'
    doc.updatedBy = '张明远（已提交主治审核）'
    return structuredClone(doc)
  },
  'POST /emr/sign': async (body: { id: string; doctorName: string }) => {
    await delay(260)
    const doc = db.emrDocs.find((d) => d.id === body.id)
    if (!doc) throw new Error('病历不存在')
    if (doc.evidence.gate === 'BLOCKED') throw new Error('存在阻断项，不允许签名')
    doc.status = 'SIGNED'
    doc.reviewStage = 'SIGNED'
    doc.signedAt = new Date().toLocaleString('zh-CN', { hour12: false }).slice(0, 16)
    doc.signedBy = body.doctorName
    doc.contentHash = `sha256:${Math.random().toString(16).slice(2, 8)}...${Math.random().toString(16).slice(2, 6)}`
    return structuredClone(doc)
  },
  'POST /emr/qc-return': async (body: { id: string; reason: string }) => {
    await delay(240)
    const doc = db.emrDocs.find((d) => d.id === body.id)
    if (!doc) throw new Error('病历不存在')
    if (doc.archiveNo) {
      db.toolLogs.forEach((l) => {
        if (l.archiveNo === doc.archiveNo) l.status = 'SUPERSEDED'
      })
    }
    doc.status = 'DRAFT'
    doc.reviewStage = 'RETURNED_QC'
    doc.qcReturnReason = body.reason
    doc.version += 1
    return structuredClone(doc)
  },
  'POST /emr/archive': async (body: { id: string; confirmToken: string; operator: string }) => {
    await delay(340)
    const doc = db.emrDocs.find((d) => d.id === body.id)
    if (!doc) throw new Error('病历不存在')
    if (doc.status !== 'SIGNED' || !body.confirmToken) {
      const rejectedLog: ToolCallLog = {
        id: `tl-${Date.now()}`,
        toolName: 'archive_emr_record',
        admissionNo: doc.admissionNo,
        docTitle: doc.title,
        confirmToken: body.confirmToken || 'MISSING',
        status: 'BLOCKED',
        message: '未完成主治审签或缺少确认令牌，Tool Calling 已拦截',
        calledAt: new Date().toLocaleString('zh-CN', { hour12: false }).slice(0, 16),
        operator: body.operator,
      }
      db.toolLogs.unshift(rejectedLog)
      throw new Error(rejectedLog.message)
    }
    const archiveNo = `AR-20261219-${String(db.toolLogs.length + 101)}`
    doc.status = 'ARCHIVED'
    doc.reviewStage = 'ARCHIVED'
    doc.archiveNo = archiveNo
    const log: ToolCallLog = {
      id: `tl-${Date.now()}`,
      toolName: 'archive_emr_record',
      admissionNo: doc.admissionNo,
      docTitle: doc.title,
      confirmToken: body.confirmToken,
      status: 'SUCCEEDED',
      message: '已验证签名哈希与一次性确认令牌，生成不可变归档快照',
      archiveNo,
      calledAt: new Date().toLocaleString('zh-CN', { hour12: false }).slice(0, 16),
      operator: body.operator,
    }
    db.toolLogs.unshift(log)
    return { doc: structuredClone(doc), log }
  },
  'GET /emr/versions': async () => {
    await delay(120)
    return structuredClone(db.versions)
  },
  'GET /emr/tool-logs': async () => {
    await delay(120)
    return structuredClone(db.toolLogs)
  },
  'GET /discharge/summary': async () => {
    await delay(140)
    return {
      charges: structuredClone(db.charges),
      timeline: structuredClone(db.timeline),
    }
  },
  'POST /discharge/settle-mock': async () => {
    await delay(260)
    db.charges.pending = 0
    db.charges.debtWarning = false
    db.charges.settlementStatus = 'SETTLED'
    db.charges.items.forEach((i) => { i.status = 'SUBMITTED' })
    return structuredClone(db.charges)
  },
  'GET /admin/configs': async () => {
    await delay(120)
    return structuredClone(db.adminConfigs)
  },
}
