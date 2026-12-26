package com.carelink.inpatient.application.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AssistantSessionTitlesTest {

    @Test
    void derivesPatientAndMatter() {
        assertEquals("张心内·过敏史", AssistantSessionTitles.derive("张心内的过敏史是什么？只说过敏。"));
        assertEquals("孙降级·病历草稿", AssistantSessionTitles.derive("给孙降级写一份日常病程记录草稿"));
        assertEquals("派工指派", AssistantSessionTitles.derive("新任务派给谁？帮我派工"));
        assertEquals("张心内·费用结算", AssistantSessionTitles.derive("查一下张心内的费用和自付金额"));
    }

    @Test
    void fallsBackToCleanedQuestionTruncated() {
        assertEquals("青霉素能用头孢", AssistantSessionTitles.derive("请帮我查一下青霉素能用头孢吗？"));
        assertTrue(AssistantSessionTitles.derive("这是一个非常非常长的没有关键词的问题需要截断处理掉后面部分").length() <= 17);
        assertEquals("新会话", AssistantSessionTitles.derive(""));
        assertEquals("新会话", AssistantSessionTitles.derive(null));
    }

    @Test
    void legacyIdTitlesDerivedFromFirstMessage() {
        assertEquals("张心内·过敏史",
                AssistantSessionTitles.displayTitle("3de70cda0a2045e2b8323aa21c267a19", "张心内的过敏史是什么？"));
        assertEquals("新会话", AssistantSessionTitles.displayTitle("12345", null));
        assertEquals("新会话", AssistantSessionTitles.displayTitle("会话 3", ""));
        assertEquals("旧主题", AssistantSessionTitles.displayTitle("旧主题", null));
    }
}
