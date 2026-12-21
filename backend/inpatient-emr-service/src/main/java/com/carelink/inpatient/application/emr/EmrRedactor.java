package com.carelink.inpatient.application.emr;

import java.util.Collection;
import java.util.regex.Pattern;

/**
 * 送入模型或写入快照前去掉姓名、证件号、手机号和工号。替换是字面量，不回写原文。
 */
public final class EmrRedactor {

    private static final Pattern PHONE = Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");
    private static final Pattern ID_CARD = Pattern.compile("(?<!\\d)\\d{17}[\\dXx](?!\\d)");
    private static final Pattern EMPLOYEE = Pattern.compile("EMP-[A-Za-z0-9]+");

    private EmrRedactor() {
    }

    public static String redact(String text, Collection<String> secrets) {
        if (text == null || text.isEmpty()) {
            return text == null ? "" : text;
        }
        String cleaned = text;
        if (secrets != null) {
            for (String secret : secrets) {
                if (secret == null) {
                    continue;
                }
                String token = secret.trim();
                if (token.length() < 2) {
                    continue;
                }
                cleaned = cleaned.replace(token, "[REDACTED]");
            }
        }
        cleaned = PHONE.matcher(cleaned).replaceAll("[REDACTED_PHONE]");
        cleaned = ID_CARD.matcher(cleaned).replaceAll("[REDACTED_ID]");
        cleaned = EMPLOYEE.matcher(cleaned).replaceAll("[REDACTED_EMPLOYEE]");
        return cleaned;
    }
}
