package com.carelink.inpatient.application.common;

import java.util.Comparator;

/**
 * 床号/房号自然序（全站唯一实现，与前端 utils/listOrdering.naturalCompare 一致）：
 * 连续数字段按数值比较，2 床在 10 床前、501-2 在 501-10 前，其余字符按字典序。
 * 床位列表、空床查询、患者列表、交接班排序统一走本类，禁止再用字符串序排床号。
 */
public final class NaturalOrder {

    private NaturalOrder() {
    }

    /** 可空字符串的自然序比较器：空值沉底。 */
    public static Comparator<String> comparator() {
        return Comparator.nullsLast(NaturalOrder::compare);
    }

    public static int compare(String left, String right) {
        int i = 0;
        int j = 0;
        while (i < left.length() && j < right.length()) {
            char a = left.charAt(i);
            char b = right.charAt(j);
            if (Character.isDigit(a) && Character.isDigit(b)) {
                int iEnd = i;
                while (iEnd < left.length() && Character.isDigit(left.charAt(iEnd))) {
                    iEnd++;
                }
                int jEnd = j;
                while (jEnd < right.length() && Character.isDigit(right.charAt(jEnd))) {
                    jEnd++;
                }
                String numA = stripLeadingZeros(left.substring(i, iEnd));
                String numB = stripLeadingZeros(right.substring(j, jEnd));
                if (numA.length() != numB.length()) {
                    return Integer.compare(numA.length(), numB.length());
                }
                int byNumber = numA.compareTo(numB);
                if (byNumber != 0) {
                    return byNumber;
                }
                i = iEnd;
                j = jEnd;
            } else {
                if (a != b) {
                    return Character.compare(a, b);
                }
                i++;
                j++;
            }
        }
        int remaining = Integer.compare(left.length() - i, right.length() - j);
        return remaining != 0 ? remaining : left.compareTo(right);
    }

    /**
     * 自然序排序键（落库 bed.bed_no_sort_key，V17）：每个数字段补零至 16 位，
     * 字符串序即自然序（2床&lt;10床、501-2&lt;501-10），供 DB 分页 ORDER BY 使用。
     * 与 {@link #compare} 口径一致；数值相等而写法不同（01 与 1）排序键相同，
     * 调用方以原床号作次序兜底。null/空返回 null（排序沉底）。
     */
    public static String sortKey(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        StringBuilder key = new StringBuilder(trimmed.length() + 16);
        int i = 0;
        while (i < trimmed.length()) {
            char c = trimmed.charAt(i);
            if (Character.isDigit(c)) {
                int end = i;
                while (end < trimmed.length() && Character.isDigit(trimmed.charAt(end))) {
                    end++;
                }
                String digits = stripLeadingZeros(trimmed.substring(i, end));
                key.append("0".repeat(Math.max(0, 16 - digits.length()))).append(digits);
                i = end;
            } else {
                key.append(c);
                i++;
            }
        }
        return key.toString();
    }

    private static String stripLeadingZeros(String digits) {
        int index = 0;
        while (index < digits.length() - 1 && digits.charAt(index) == '0') {
            index++;
        }
        return digits.substring(index);
    }
}
