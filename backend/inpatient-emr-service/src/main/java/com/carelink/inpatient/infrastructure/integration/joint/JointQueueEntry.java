package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.application.port.OutpatientPort.OutpatientCallView;
import com.carelink.inpatient.application.port.OutpatientPort.OutpatientCheckInView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.RegistrationInternalFeignClient.RegistrationOrderView;

import java.time.LocalDate;
import java.time.OffsetDateTime;

/** joint 叫号队列条目（V21 version CAS）与无状态视图/校验辅助，自 JointOutpatientAdapter 抽出。 */
final class JointQueueEntry {
    final String registrationId;
    String patientId;
    String doctorId;
    String departmentId;
    LocalDate visitDate;
    Integer queueNo;
    String status;
    OffsetDateTime checkedInAt;
    OffsetDateTime calledAt;
    String calledBy;
    int callCount;
    String skipReason;
    OffsetDateTime arrivedAt;
    boolean checkInSynced;
    boolean completeSynced;
    long version;
    /** 已确认落库（自库重载或 persist 成功）；false 时刷新合并即使无字段变化也重试落库。 */
    boolean persistedKnown;

    JointQueueEntry(
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            LocalDate visitDate,
            Integer queueNo,
            String status
    ) {
        this.registrationId = registrationId;
        this.patientId = patientId;
        this.doctorId = doctorId;
        this.departmentId = departmentId;
        this.visitDate = visitDate;
        this.queueNo = queueNo;
        this.status = status;
    }

    /** 字段快照（刷新合并前后比对用，决定是否需要 persist）。 */
    JointQueueEntry copy() {
        JointQueueEntry snapshot = new JointQueueEntry(
                registrationId, patientId, doctorId, departmentId, visitDate, queueNo, status);
        snapshot.checkedInAt = checkedInAt;
        snapshot.calledAt = calledAt;
        snapshot.calledBy = calledBy;
        snapshot.callCount = callCount;
        snapshot.skipReason = skipReason;
        snapshot.arrivedAt = arrivedAt;
        snapshot.checkInSynced = checkInSynced;
        snapshot.completeSynced = completeSynced;
        snapshot.version = version;
        snapshot.persistedKnown = persistedKnown;
        return snapshot;
    }

    /** 落库字段是否一致（不比 version/persistedKnown 等本地簿记字段）。 */
    boolean samePersistedStateAs(JointQueueEntry other) {
        return other != null
                && java.util.Objects.equals(patientId, other.patientId)
                && java.util.Objects.equals(doctorId, other.doctorId)
                && java.util.Objects.equals(departmentId, other.departmentId)
                && java.util.Objects.equals(visitDate, other.visitDate)
                && java.util.Objects.equals(queueNo, other.queueNo)
                && java.util.Objects.equals(status, other.status)
                && java.util.Objects.equals(checkedInAt, other.checkedInAt)
                && java.util.Objects.equals(calledAt, other.calledAt)
                && java.util.Objects.equals(calledBy, other.calledBy)
                && callCount == other.callCount
                && java.util.Objects.equals(skipReason, other.skipReason)
                && java.util.Objects.equals(arrivedAt, other.arrivedAt)
                && checkInSynced == other.checkInSynced
                && completeSynced == other.completeSynced;
    }
}

/** 无状态辅助：余组订单元数据合并、归属校验、视图组装、文本校验。 */
final class JointOutpatientSupport {

    private JointOutpatientSupport() {
    }

    static void mergeOrderMetadata(JointQueueEntry entry, RegistrationOrderView order) {
    if (order.patientId() != null && !order.patientId().isBlank()) {
        entry.patientId = order.patientId();
    }
    if (order.doctorId() != null && !order.doctorId().isBlank()) {
        entry.doctorId = order.doctorId();
    }
    if (order.effectiveDepartmentId() != null && !order.effectiveDepartmentId().isBlank()) {
        entry.departmentId = order.effectiveDepartmentId();
    }
    if (order.visitDate() != null) {
        entry.visitDate = order.visitDate();
    }
    // 本地 queueNo 已定（含过号恢复排到队尾的新号）时不被余组原号覆盖
    if (entry.queueNo == null && order.queueNo() != null) {
        entry.queueNo = order.queueNo();
    }
    }
    static void requireOwnership(JointQueueEntry entry, String doctorId) {
    if (entry.doctorId == null || !entry.doctorId.equals(doctorId)) {
        throw new DomainExceptions.AccessDeniedForResourceException("挂号单不属于当前医生");
    }
    }
    static String normalizeStatus(String status) {
    return status == null || status.isBlank() ? "RESERVED" : status.trim();
    }
    static int queueNoOf(OutpatientCallView view) {
    return view.queueNo() == null ? Integer.MAX_VALUE : view.queueNo();
    }
    static OutpatientCheckInView checkInView(JointQueueEntry entry) {
    return new OutpatientCheckInView(
            entry.registrationId,
            entry.patientId,
            entry.doctorId,
            entry.departmentId,
            entry.visitDate,
            entry.queueNo,
            entry.status,
            entry.checkedInAt
    );
    }
    static OutpatientCallView callView(JointQueueEntry entry) {
    return new OutpatientCallView(
            entry.registrationId,
            entry.patientId,
            entry.doctorId,
            entry.departmentId,
            entry.visitDate,
            entry.queueNo,
            entry.status,
            entry.calledAt,
            entry.calledBy,
            entry.callCount,
            entry.skipReason,
            entry.arrivedAt
    );
    }
    static void requireText(String value, String label) {
    if (value == null || value.isBlank()) {
        throw new DomainExceptions.ValidationException(label + "不能为空");
    }
    }
    static String requiredText(String raw, String label) {
    requireText(raw, label);
    return raw.trim();
    }

    /** 以库中条目收敛内存条目（调用方须持有适配器 lock）。 */
    static void adopt(JointQueueEntry entry, JointQueueEntry db) {
        entry.patientId = db.patientId;
        entry.doctorId = db.doctorId;
        entry.departmentId = db.departmentId;
        entry.visitDate = db.visitDate;
        entry.queueNo = db.queueNo;
        entry.status = db.status;
        entry.checkedInAt = db.checkedInAt;
        entry.calledAt = db.calledAt;
        entry.calledBy = db.calledBy;
        entry.callCount = db.callCount;
        entry.skipReason = db.skipReason;
        entry.arrivedAt = db.arrivedAt;
        entry.checkInSynced = db.checkInSynced;
        entry.completeSynced = db.completeSynced;
        entry.version = db.version;
        entry.persistedKnown = true;
    }

    static JointQueueEntry fromRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        JointQueueEntry entry = new JointQueueEntry(
                rs.getString("registration_id"),
                rs.getString("patient_id"),
                rs.getString("doctor_id"),
                rs.getString("department_id"),
                rs.getDate("visit_date") == null ? null : rs.getDate("visit_date").toLocalDate(),
                (Integer) rs.getObject("queue_no"),
                rs.getString("status"));
        entry.checkedInAt = toOffset(rs.getTimestamp("checked_in_at"));
        entry.calledAt = toOffset(rs.getTimestamp("called_at"));
        entry.calledBy = rs.getString("called_by");
        entry.callCount = rs.getInt("call_count");
        entry.skipReason = rs.getString("skip_reason");
        try {
            entry.arrivedAt = toOffset(rs.getTimestamp("arrived_at"));
        } catch (java.sql.SQLException ex) {
            entry.arrivedAt = null; // V12 前旧表无 arrived_at 列时降级
        }
        try {
            entry.version = rs.getLong("version");
            if (rs.wasNull()) {
                entry.version = 0;
            }
        } catch (java.sql.SQLException ex) {
            entry.version = 0; // V21 前旧表无 version 列时降级
        }
        entry.checkInSynced = rs.getInt("check_in_synced") != 0;
        entry.completeSynced = rs.getInt("complete_synced") != 0;
        entry.persistedKnown = true;
        return entry;
    }

    static java.sql.Timestamp toTimestamp(OffsetDateTime value) {
        return value == null ? null
                : java.sql.Timestamp.valueOf(
                        value.withOffsetSameInstant(java.time.ZoneOffset.UTC).toLocalDateTime());
    }

    static OffsetDateTime toOffset(java.sql.Timestamp value) {
        return value == null ? null : value.toLocalDateTime().atOffset(java.time.ZoneOffset.UTC);
    }

    static boolean isMissingVersionColumn(RuntimeException ex) {
        // Spring BadSqlGrammarException 的 message 只含 SQL，列名错误在 cause 链里。
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            String message = String.valueOf(cause.getMessage()).toLowerCase(java.util.Locale.ROOT);
            if (message.contains("version") && (message.contains("not found")
                    || message.contains("unknown column") || message.contains("doesn't exist"))) {
                return true;
            }
        }
        return false;
    }
}
