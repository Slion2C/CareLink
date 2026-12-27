package com.carelink.inpatient.domain.service;

import java.util.Comparator;

/**
 * 床号/单号自然序纯算法（零框架依赖）：2 排在 10 前，501-2 排在 501-10 前。
 */
public final class NaturalOrderKey {

    private NaturalOrderKey() {
    }

    public static Comparator<String> comparator() {
        return Comparator.nullsLast(NaturalOrderKey::compare);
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
