package com.carelink.inpatient.contract;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.infrastructure.config.DemoSeedRunner;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrTemplateEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrTemplateMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 主控契约测试：验证 DemoSeedRunner 预置的住院与门诊病历模板均包含完整中文 section.title 与初始 defaultContent 章节，
 * 避免新建或 AI 生成病历时出现 chiefComplaint 等裸英文标题。
 */
@SpringBootTest
@ActiveProfiles("test")
class EmrTemplateChineseSectionTitleContractTest {

    @Autowired
    private DemoSeedRunner demoSeedRunner;

    @Autowired
    private EmrTemplateMapper emrTemplateMapper;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    @DisplayName("预置住院与门诊模板的所有章节均包含中文 title 且默认正文含结构化中文章节")
    void seededTemplatesShouldHaveChineseSectionTitlesAndDefaultSections() throws Exception {
        demoSeedRunner.seed();

        List<String> codes = List.of(
                "TPL_ADMISSION",
                "TPL_FIRST_COURSE",
                "TPL_DAILY_COURSE",
                "TPL_DISCHARGE",
                "TPL_OUTPATIENT_INITIAL",
                "TPL_OUTPATIENT_FOLLOWUP"
        );
        for (String code : codes) {
            EmrTemplateEntity tpl = emrTemplateMapper.selectOne(new LambdaQueryWrapper<EmrTemplateEntity>()
                    .eq(EmrTemplateEntity::getCode, code)
                    .eq(EmrTemplateEntity::getTemplateVersion, "1.0"));
            assertThat(tpl).as("模板 %s 应存在", code).isNotNull();

            JsonNode schema = objectMapper.readTree(tpl.getSectionSchemaJson());
            JsonNode sections = schema.path("sections");
            assertThat(sections.isArray() && sections.size() >= 4)
                    .as("模板 %s 应定义完整结构化章节", code)
                    .isTrue();
            for (JsonNode node : sections) {
                String sectionCode = node.path("code").asText("");
                String title = node.path("title").asText("");
                assertThat(title).as("模板 %s 章节 %s 标题应为中文", code, sectionCode)
                        .isNotBlank()
                        .isNotEqualTo(sectionCode)
                        .matches(".*[\\u4e00-\\u9fa5].*");
            }

            JsonNode defaults = objectMapper.readTree(tpl.getDefaultContentJson());
            JsonNode defaultSections = defaults.path("sections");
            assertThat(defaultSections.isArray() && defaultSections.size() == sections.size())
                    .as("模板 %s defaultContent 应预置对应中文章节", code)
                    .isTrue();
            for (JsonNode node : defaultSections) {
                String sectionCode = node.path("code").asText("");
                String title = node.path("title").asText("");
                assertThat(title).as("模板 %s 默认章节 %s 标题应为中文", code, sectionCode)
                        .isNotBlank()
                        .isNotEqualTo(sectionCode)
                        .matches(".*[\\u4e00-\\u9fa5].*");
            }
        }
    }
}
