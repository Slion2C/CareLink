package com.carelink.inpatient.application.ai;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 会话标题提炼：首条用户问题 → 主题式标题（约 16 字），
 * 优先「患者姓名·事项」（如「张心内·过敏史」），无问题时「新会话」。
 * 存量编号/原文标题在列表展示时按首条消息重新派生，不迁移数据。
 */
public final class AssistantSessionTitles {

    public static final String NEW_SESSION = "新会话";
    private static final int MAX_LENGTH = 16;

    /** 事项关键词（按优先级，先命中先用）→ 标题事项名。 */
    private static final List<String[]> MATTERS = List.of(
            new String[]{"过敏", "过敏史"},
            new String[]{"派工|派给|指派护士|护士分配", "派工指派"},
            new String[]{"质控退回|退回病历", "质控退回"},
            new String[]{"病程记录|病历草稿|写.*草稿|日常病程", "病历草稿"},
            new String[]{"出院小结", "出院小结"},
            new String[]{"危急值", "危急值"},
            new String[]{"医嘱", "医嘱"},
            new String[]{"费用|结算|医保|自付", "费用结算"},
            new String[]{"检验|检查结果|化验", "检验检查"},
            new String[]{"入院|收住院", "入院办理"},
            new String[]{"出院", "出院办理"},
            new String[]{"床位|调床|转床", "床位调配"},
            new String[]{"交接班|交班", "交接班"},
            new String[]{"护理任务|护理分期", "护理任务"},
            new String[]{"病历", "病历查询"},
            new String[]{"诊断|病情|生命体征|体征", "病情查询"},
            new String[]{"知识库|规范|指南", "规范检索"}
    );

    /** 患者姓名提取：「给X写/查」「X的过敏/医嘱…」「查一下X」。姓名 2-4 个汉字。 */
    private static final List<Pattern> NAME_PATTERNS = List.of(
            Pattern.compile("给([\\u4e00-\\u9fa5]{2,4}?)(?:写|查|看|开|派|办|做)"),
            Pattern.compile("^([\\u4e00-\\u9fa5]{2,4}?)的"),
            Pattern.compile("(?:查一下|查询|看看|看一下)([\\u4e00-\\u9fa5]{2,4}?)(?:的|，|,|。|？|\\?|$)"),
            Pattern.compile("([\\u4e00-\\u9fa5]{2,4}?)的(?:过敏|医嘱|费用|病历|病情|诊断|检查|检验|床位|出院|入院)")
    );

    /** 编号式旧标题：纯数字、UUID/十六进制串、会话编号样式。 */
    private static final Pattern ID_LIKE = Pattern.compile(
            "^[0-9]+$|^[0-9a-fA-F]{16,}(-e[0-9A-Za-z_-]+)?$|^[0-9a-fA-F-]{32,}$|^会话\\s*[0-9]+$");

    private AssistantSessionTitles() {
    }

    public static boolean isIdLikeTitle(String title) {
        return title == null || title.isBlank() || NEW_SESSION.equals(title.trim())
                || ID_LIKE.matcher(title.trim()).matches();
    }

    /** 由首条用户问题提炼标题；无问题返回「新会话」。 */
    public static String derive(String firstUserMessage) {
        if (firstUserMessage == null || firstUserMessage.isBlank()) {
            return NEW_SESSION;
        }
        String message = firstUserMessage.trim();
        String matter = null;
        for (String[] entry : MATTERS) {
            if (Pattern.compile(entry[0]).matcher(message).find()) {
                matter = entry[1];
                break;
            }
        }
        String name = extractPatientName(message);
        if (name != null && matter != null) {
            return truncate(name + "·" + matter);
        }
        if (matter != null) {
            return matter;
        }
        if (name != null) {
            return truncate(name + "·咨询");
        }
        return truncate(cleanQuestion(message));
    }

    /**
     * 列表展示标题：有首条用户消息时一律按主题派生（覆盖存量编号/原文截断标题），
     * 无消息时保留非编号的存量标题，否则「新会话」。
     */
    public static String displayTitle(String storedTitle, String firstUserMessage) {
        if (firstUserMessage != null && !firstUserMessage.isBlank()) {
            return derive(firstUserMessage);
        }
        return isIdLikeTitle(storedTitle) ? NEW_SESSION : storedTitle.trim();
    }

    private static String extractPatientName(String message) {
        for (Pattern pattern : NAME_PATTERNS) {
            Matcher matcher = pattern.matcher(message);
            if (matcher.find()) {
                String name = matcher.group(1);
                // 排除把事项词误当姓名（如「过敏的…」「医嘱的…」）
                if (name != null && !name.matches(".*(过敏|医嘱|费用|病历|病情|诊断|检查|检验|床位|出院|入院|护士|患者|医生).*")) {
                    return name;
                }
            }
        }
        return null;
    }

    /** 去掉口语填充与句尾问法，保留问题主体。 */
    private static String cleanQuestion(String message) {
        String cleaned = message
                .replaceAll("^(请|麻烦|帮我|帮忙|查一下|查询一下|看一下|我想问一下|问一下)+", "")
                .replaceAll("[？?。！!，,；;：:]+$", "")
                .replaceAll("(是什么|怎么样|如何|吗|呢|只说.*|简单说.*)$", "")
                .trim();
        return cleaned.isEmpty() ? NEW_SESSION : cleaned;
    }

    private static String truncate(String text) {
        return text.length() > MAX_LENGTH ? text.substring(0, MAX_LENGTH) + "…" : text;
    }
}
