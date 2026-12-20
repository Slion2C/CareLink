package com.carelink.inpatient.application.emr;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EmrSignatureKeyTest {

    @Test
    void usesConfiguredSecretOrDerivesFromJwtSecret() throws Exception {
        String jwt = "carelink-test-jwt-secret-key-at-least-32-bytes-long-2026";
        String configured = "12345678901234567890123456789012";
        assertThat(EmrSignatureKeys.signingKey(configured, jwt))
                .isEqualTo(configured.getBytes(StandardCharsets.UTF_8));
        byte[] derived = MessageDigest.getInstance("SHA-256")
                .digest((jwt + "|emr-signature").getBytes(StandardCharsets.UTF_8));
        assertThat(EmrSignatureKeys.signingKey("  ", jwt)).isEqualTo(derived).hasSize(32);
        assertThat(EmrSignatureKeys.signingKey(null, jwt)).isEqualTo(derived);
        assertThatThrownBy(() -> EmrSignatureKeys.signingKey("too-short", jwt))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> EmrSignatureKeys.signingKey("", "short"))
                .isInstanceOf(IllegalStateException.class);
    }
}
