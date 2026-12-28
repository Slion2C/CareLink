package com.carelink.inpatient.application.emr;

import com.carelink.inpatient.application.port.AuditPort;
import org.springframework.stereotype.Component;

/**
 * 把 AuditPort（落审计表实现）装配进静态数据范围工具 ClinicalAccess，
 * 使「仅靠科室命中放行」的跨病区读取/写操作能写审计（见 ClinicalAccess 类注释）。
 */
@Component
class ClinicalAccessAuditConfig {

    ClinicalAccessAuditConfig(AuditPort auditPort) {
        ClinicalAccess.setAuditPort(auditPort);
    }
}
