package com.carelink.inpatient.application.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 长期记忆隐私过滤：患者姓名/住院号/床号不进记忆，偏好语义保留。 */
class AssistantMemorySanitizeTest {

    private static final List<String> TOKENS = List.of("孙降级", "10004", "ZY20260001");

    @Test
    @DisplayName("已知患者姓名/编号/住院号精确替换，床号模式兜底")
    void sanitizesKnownTokensAndBed() {
        String safe = AssistantChatService.sanitizeMemoryText(
                "记住孙降级（10004）在301-01床，住院号ZY20260001，以后都先核对过敏史", TOKENS);
        assertThat(safe).doesNotContain("孙降级", "10004", "301-01", "ZY20260001");
        assertThat(safe).contains("以后都先核对过敏史");
    }

    @Test
    @DisplayName("无词表时「患者+姓名」、床号、住院号、电话模式仍脱敏，普通词组不误伤")
    void sanitizesByPatternWithoutTokens() {
        String safe = AssistantChatService.sanitizeMemoryText(
                "患者王小明的家属电话13812345678，12床，床号302-02，住院号：ZY99；患者信息以后都先看过敏",
                List.of());
        assertThat(safe).doesNotContain("王小明", "13812345678", "12床", "302-02", "ZY99");
        assertThat(safe).contains("患者信息以后都先看过敏");
        // 记忆日期前缀不得被床号模式误伤
        assertThat(AssistantChatService.sanitizeMemoryText("[2026-12-25·显式] 记住先看过敏", List.of()))
                .isEqualTo("[2026-12-25·显式] 记住先看过敏");
    }

    @Test
    @DisplayName("不含患者标识的偏好原样保留")
    void keepsPlainPreference() {
        assertThat(AssistantChatService.sanitizeMemoryText("我习惯先看危急值再看医嘱", TOKENS))
                .isEqualTo("我习惯先看危急值再看医嘱");
    }
}
