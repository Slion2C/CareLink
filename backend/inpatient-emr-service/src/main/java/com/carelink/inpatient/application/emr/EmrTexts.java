package com.carelink.inpatient.application.emr;

import com.carelink.inpatient.application.emr.EmrDocuments.Section;
import com.carelink.inpatient.application.emr.EmrDocuments.Stored;
import com.carelink.inpatient.application.emr.EmrModels.SectionInput;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import java.util.ArrayList;
import java.util.List;

public final class EmrTexts {

    private EmrTexts() {
    }

    public record SectionView(String code, String title, String content) {
    }

    public record StoredView(String json, String hash, String plain) {
    }

    public static String sha256(String text) {
        return EmrDocuments.sha256(text);
    }

    public static List<SectionView> read(ObjectMapper mapper, String raw) {
        List<SectionView> views = new ArrayList<>();
        for (Section section : EmrDocuments.read(mapper, raw)) {
            views.add(new SectionView(section.code(), section.title(), section.content()));
        }
        return List.copyOf(views);
    }

    public static StoredView store(ObjectMapper mapper, List<SectionView> sections) {
        List<SectionInput> inputs = new ArrayList<>();
        if (sections != null) {
            for (SectionView section : sections) {
                inputs.add(new SectionInput(
                        section.code(),
                        section.title(),
                        section.content() == null ? "" : section.content(),
                        JsonNodeFactory.instance.objectNode()
                ));
            }
        }
        Stored stored = EmrDocuments.store(mapper, inputs, null);
        return new StoredView(stored.json(), stored.hash(), stored.plain());
    }
}
