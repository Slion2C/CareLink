package com.carelink.inpatient.application.config;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;

final class ConfigChecks {

    private ConfigChecks() {
    }

    static String required(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        return value.trim();
    }

    static String optional(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    static String oneOf(String value, Set<String> allowed, String label) {
        String text = required(value, label);
        if (!allowed.contains(text)) {
            throw new DomainExceptions.ValidationException(label + "不在允许范围内");
        }
        return text;
    }

    static int atLeastOne(Integer value, String label) {
        if (value == null || value < 1) {
            throw new DomainExceptions.ValidationException(label + "必须大于等于 1");
        }
        return value;
    }

    static int atLeastZero(Integer value, String label) {
        if (value == null || value < 0) {
            throw new DomainExceptions.ValidationException(label + "不能为负");
        }
        return value;
    }

    static int sortNo(Integer value) {
        if (value == null) {
            return 0;
        }
        if (value < 0) {
            throw new DomainExceptions.ValidationException("排序号不能为负");
        }
        return value;
    }

    static BigDecimal money(BigDecimal value, String label) {
        if (value == null) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        if (value.compareTo(BigDecimal.ZERO) < 0) {
            throw new DomainExceptions.ValidationException(label + "不能为负");
        }
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    static long requiredId(String raw, String label) {
        String text = required(raw, label);
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "格式错误");
        }
    }

    static Long optionalLongId(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return requiredId(raw, label);
    }

    static Long actorId(AuthenticatedActor actor) {
        if (actor == null || actor.userId() == null) {
            return null;
        }
        try {
            return Long.valueOf(actor.userId());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static String idText(Long id) {
        return id == null ? null : Long.toString(id);
    }

    static OffsetDateTime utc(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    static BigDecimal moneyView(BigDecimal value) {
        if (value == null) {
            return null;
        }
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    static boolean flag(Integer value) {
        return value != null && value != 0;
    }

    static int flag(boolean value) {
        return value ? 1 : 0;
    }

    static String canonical(ObjectMapper objectMapper, Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }
}
