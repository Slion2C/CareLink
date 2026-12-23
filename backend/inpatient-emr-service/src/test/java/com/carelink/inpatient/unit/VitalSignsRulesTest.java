package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.consultation.ConsultationModels.ConsultationSaveRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VitalSignsRulesTest {

    private static void requirePlausible(String physicalExam) throws Exception {
        Class<?> rules = Class.forName("com.carelink.inpatient.application.consultation.VitalSignsRules");
        Method method = rules.getDeclaredMethod("requirePlausible", String.class);
        method.setAccessible(true);
        try {
            method.invoke(null, physicalExam);
        } catch (InvocationTargetException ex) {
            if (ex.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw ex;
        }
    }

    @Test
    void rejectsImpossibleVitals() {
        assertThrows(DomainExceptions.ValidationException.class,
                () -> requirePlausible("生命体征：体温 99 ℃，脉搏 72 次/分"));
        assertThrows(DomainExceptions.ValidationException.class,
                () -> requirePlausible("生命体征：SpO₂ 150%"));
        assertThrows(DomainExceptions.ValidationException.class,
                () -> requirePlausible("生命体征：血压 80/120 mmHg"));
        assertThrows(DomainExceptions.ValidationException.class,
                () -> requirePlausible("生命体征：疼痛评分 11/10"));
    }

    @Test
    void acceptsAbnormalButPlausibleVitals() throws Exception {
        requirePlausible("生命体征：体温 38.5 ℃，脉搏 110 次/分，呼吸 22 次/分，血压 160/95 mmHg，SpO₂ 93%，疼痛评分 7/10");
        requirePlausible("");
        requirePlausible(null);
        assertTrue(new ConsultationSaveRequest("主诉", null, null, null, null, null, null) != null);
    }
}
