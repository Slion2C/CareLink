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

        assertThat(JointErrorMapper.unwrap(200, "ok", "payload")).isEqualTo("payload");
        assertThatThrownBy(() -> JointErrorMapper.unwrap(50003, "denied", "ignored"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThatThrownBy(() -> JointErrorMapper.unwrap(50008, "conflict", null))
                .isInstanceOf(DomainExceptions.IdempotencyConflictException.class);
        assertThatThrownBy(() -> JointErrorMapper.unwrap(200, "empty", null))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);
    }
}
