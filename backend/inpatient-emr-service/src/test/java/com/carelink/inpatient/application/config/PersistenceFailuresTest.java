package com.carelink.inpatient.application.config;

import com.carelink.inpatient.application.common.PersistenceFailures;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PersistenceFailuresTest {

    @Test
    void updateZeroRowsIsVersionConflict() {
        assertThatThrownBy(() -> PersistenceFailures.update(() -> 0, "编码已存在"))
                .isInstanceOf(DomainExceptions.ConcurrencyConflictException.class)
                .hasMessage(PersistenceFailures.VERSION_CONFLICT_MESSAGE)
                .extracting(ex -> ((DomainExceptions.ConcurrencyConflictException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VERSION_CONFLICT);
        assertThat(ErrorCode.VERSION_CONFLICT.getCode()).isEqualTo(50007);
    }

    @Test
    void duplicateKeyMapsToStateConflict() {
        assertThatThrownBy(() -> PersistenceFailures.insert(() -> {
            throw new DuplicateKeyException("Duplicate entry 'X' for key 'uk_code'");
        }, "编码已存在"))
                .isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessage("编码已存在")
                .extracting(ex -> ((DomainExceptions.StateConflictException) ex).getErrorCode().getCode())
                .isEqualTo(50005);
    }
}
