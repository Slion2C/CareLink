package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.JointErrorMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JointErrorMapperTest {

    @Test
    void mapsHttpStatusAndBusinessCodeOntoDomainExceptions() {
        assertThat(JointErrorMapper.fromHttpStatus(403, "denied"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThat(JointErrorMapper.fromHttpStatus(409, "conflict"))
                .isInstanceOf(DomainExceptions.IdempotencyConflictException.class);
        assertThat(JointErrorMapper.fromHttpStatus(500, "down"))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);
        assertThat(JointErrorMapper.fromHttpStatus(404, "无对应档案"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class)
                .hasMessage("无对应档案");

        assertThat(JointErrorMapper.fromBusinessCode(403, "denied"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThat(JointErrorMapper.fromBusinessCode(50003, "denied"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThat(JointErrorMapper.fromBusinessCode(404, "无对应档案"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
        assertThat(JointErrorMapper.fromBusinessCode(50004, "无对应档案"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
        assertThat(JointErrorMapper.fromBusinessCode(409, "conflict"))
                .isInstanceOf(DomainExceptions.IdempotencyConflictException.class);
        assertThat(JointErrorMapper.fromBusinessCode(50008, "conflict"))
                .isInstanceOf(DomainExceptions.IdempotencyConflictException.class);
        assertThat(JointErrorMapper.fromBusinessCode(50010, "down"))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);

        assertThatThrownBy(() -> JointErrorMapper.unwrap(404, "COM-09 无医生档案", null))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class)
                .hasMessage("COM-09 无医生档案");

        // 余组 42/43/45xxx 码段按尾号归类：003→403、004→404、005/009→409，其余 424
        assertThat(JointErrorMapper.fromBusinessCode(45003, "权限不足"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThat(JointErrorMapper.fromBusinessCode(45004, "不存在"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
        assertThat(JointErrorMapper.fromBusinessCode(45005, "冲突"))
                .isInstanceOf(DomainExceptions.IdempotencyConflictException.class);
        assertThat(JointErrorMapper.fromBusinessCode(42009, "幂等冲突"))
                .isInstanceOf(DomainExceptions.IdempotencyConflictException.class);
        assertThat(JointErrorMapper.fromBusinessCode(43003, "权限不足"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThat(JointErrorMapper.fromBusinessCode(45999, "未知"))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);
        assertThat(JointErrorMapper.fromBusinessCode(12345, "未知"))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);
        // 业务码未知但 HTTP 已是 403/404/409 时回退 HTTP 状态
        assertThat(JointErrorMapper.fromBusinessCodeOrHttp(45999, 404, "不存在"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);

        assertThat(JointErrorMapper.unwrap(200, "ok", "payload")).isEqualTo("payload");
        assertThatThrownBy(() -> JointErrorMapper.unwrap(50003, "denied", "ignored"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThatThrownBy(() -> JointErrorMapper.unwrap(50008, "conflict", null))
                .isInstanceOf(DomainExceptions.IdempotencyConflictException.class);
        assertThatThrownBy(() -> JointErrorMapper.unwrap(200, "empty", null))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);
    }
}
