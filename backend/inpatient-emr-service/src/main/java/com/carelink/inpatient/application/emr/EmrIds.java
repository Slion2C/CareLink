package com.carelink.inpatient.application.emr;

import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;

public final class EmrIds {

    private EmrIds() {
    }

    public static long parse(String raw, String label) {
        return EmrRules.parseId(raw, label);
    }

    public static String text(Long id) {
        return EmrRules.text(id);
    }

    public static long actorId(AuthenticatedActor actor) {
        return EmrRules.actorId(actor);
    }

    public static String clip(String value, int max) {
        return EmrRules.clip(value, max);
    }
}
