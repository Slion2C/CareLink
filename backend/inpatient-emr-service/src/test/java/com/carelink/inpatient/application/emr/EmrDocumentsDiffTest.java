package com.carelink.inpatient.application.emr;

import com.carelink.inpatient.application.emr.EmrDocuments.Section;
import com.carelink.inpatient.application.emr.EmrModels.EmrDiffChange;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class EmrDocumentsDiffTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void addedAndRemovedSectionsIncludeNonEmptyFieldsWithNativeJsonValues() throws Exception {
        ObjectNode fields = mapper.createObjectNode();
        fields.put("note", "复查");
        fields.put("score", 3);
        fields.put("active", true);
        fields.put("blank", "  ");
        Section added = new Section("plan", "计划", "新计划", fields);

        List<EmrDiffChange> created = EmrDocuments.diff(List.of(), List.of(added));
        assertThat(created).hasSize(4);
        assertThat(created.get(0).changeType()).isEqualTo("ADD");
        assertThat(created.get(0).fieldCode()).isNull();
        assertThat(created.get(0).after().asText()).isEqualTo("新计划");
        assertThat(created.get(0).after().isTextual()).isTrue();
        assertThat(created.get(1).fieldCode()).isEqualTo("note");
        assertThat(created.get(1).after().asText()).isEqualTo("复查");
        assertThat(created.get(2).fieldCode()).isEqualTo("score");
        assertThat(created.get(2).after().asInt()).isEqualTo(3);
        assertThat(created.get(2).after().isNumber()).isTrue();
        assertThat(created.get(3).fieldCode()).isEqualTo("active");
        assertThat(created.get(3).after().asBoolean()).isTrue();
        assertThat(created).allSatisfy(change -> assertThat(change.sourceRefs()).isNull());

        String json = mapper.writeValueAsString(created);
        assertThat(json).contains("\"after\":\"新计划\"");
        assertThat(json).contains("\"after\":\"复查\"");
        assertThat(json).contains("\"after\":3");
        assertThat(json).contains("\"after\":true");
        assertThat(json).doesNotContain("\\\"新计划\\\"");
        assertThat(json).doesNotContain("\\\"复查\\\"");

        List<EmrDiffChange> removed = EmrDocuments.diff(List.of(added), List.of());
        assertThat(removed).hasSize(4);
        assertThat(removed.get(0).changeType()).isEqualTo("REMOVE");
        assertThat(removed.get(0).before().asText()).isEqualTo("新计划");
        assertThat(removed.get(0).after()).isNull();
        assertThat(removed.get(2).changeType()).isEqualTo("REMOVE");
        assertThat(removed.get(2).fieldCode()).isEqualTo("score");
        assertThat(removed.get(2).before().asInt()).isEqualTo(3);

        ObjectNode edited = fields.deepCopy();
        edited.put("score", 4);
        List<EmrDiffChange> updated = EmrDocuments.diff(List.of(added), List.of(new Section("plan", "计划", "新计划", edited)));
        assertThat(updated).hasSize(1);
        assertThat(updated.get(0).changeType()).isEqualTo("UPDATE");
        assertThat(updated.get(0).fieldCode()).isEqualTo("score");
        assertThat(updated.get(0).before().asInt()).isEqualTo(3);
        assertThat(updated.get(0).after().asInt()).isEqualTo(4);
    }
}
