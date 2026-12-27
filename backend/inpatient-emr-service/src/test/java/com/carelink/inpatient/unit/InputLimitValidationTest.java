package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.ai.AiModels;
import com.carelink.inpatient.application.ai.AssistantChatService;
import com.carelink.inpatient.application.discharge.DischargeModels;
import com.carelink.inpatient.application.order.OrderModels;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.service.NurseEligibilityRules;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 入参上限（仅上限，不改变必填/格式校验的既有中文报错）与护士准入纯规则。 */
class InputLimitValidationTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void chatMessageAndIntentCaps() {
        assertFalse(validator.validate(new AssistantChatService.ChatRequest(
                "x".repeat(4001), null, null, null)).isEmpty());
        assertTrue(validator.validate(new AssistantChatService.ChatRequest(
                "正常消息", null, null, null)).isEmpty());
        assertFalse(validator.validate(new AiModels.ConfirmIntentRequest(
                IntStream.range(0, 51).mapToObj(i -> "a" + i).toList(), null)).isEmpty());
    }

    @Test
    void orderItemCountAndNumericCaps() {
        OrderModels.OrderItemInput item = new OrderModels.OrderItemInput(
                "DRUG", "D1", "药", null, null, new BigDecimal("100001"), "片",
                BigDecimal.ONE, null, null, null, null, 9999, null, null, null, null);
        OrderModels.OrderCreateRequest request = new OrderModels.OrderCreateRequest(
                "LONG_TERM", null, List.of(item), null, null, null, null, null);
        // quantity 与 durationDays 两处超上限（级联校验）
        assertEquals(2, validator.validate(request).size());
        assertFalse(validator.validate(new DischargeModels.SubmitChargeRequest(
                IntStream.range(0, 501).mapToObj(i -> "c" + i).toList(), null)).isEmpty());
    }

    @Test
    void nurseEligibilityPureRules() {
        assertTrue(NurseEligibilityRules.inpatientCapable("INPATIENT"));
        assertTrue(NurseEligibilityRules.inpatientCapable("BOTH"));
        assertFalse(NurseEligibilityRules.inpatientCapable("OUTPATIENT"));
        NurseEligibilityRules.requireEligible("ACTIVE", "D1", "BOTH", "D1");
        assertThrows(DomainExceptions.AccessDeniedForResourceException.class,
                () -> NurseEligibilityRules.requireEligible("ACTIVE", "D1", "OUTPATIENT", "D1"));
        assertThrows(DomainExceptions.AccessDeniedForResourceException.class,
                () -> NurseEligibilityRules.requireEligible("ACTIVE", "D1", "INPATIENT", "D2"));
        assertThrows(DomainExceptions.AccessDeniedForResourceException.class,
                () -> NurseEligibilityRules.requireEligible("DISABLED", "D1", "INPATIENT", null));
    }
}
