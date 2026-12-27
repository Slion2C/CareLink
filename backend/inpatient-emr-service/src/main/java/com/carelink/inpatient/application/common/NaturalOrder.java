package com.carelink.inpatient.application.common;

import com.carelink.inpatient.domain.service.NaturalOrderKey;

import java.util.Comparator;

/**
 * 床号/单号自然序全站唯一入口，内部委派纯算法 {@link NaturalOrderKey}。
 */
public final class NaturalOrder {

    private NaturalOrder() {
    }

    public static Comparator<String> comparator() {
        return NaturalOrderKey.comparator();
    }

    public static int compare(String left, String right) {
        return NaturalOrderKey.compare(left, right);
    }

    public static String sortKey(String value) {
        return NaturalOrderKey.sortKey(value);
    }
}
