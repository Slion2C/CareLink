package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.ai.AiModels.ToolDescriptor;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AiToolCatalogTest {

    @Test
    void nineToolsExposeObjectSchemaAndWriteCommitRequiresConfirmation() {
        List<ToolDescriptor> tools = AiToolCatalog.tools();
        assertThat(tools).hasSize(9);
        assertThat(tools).extracting(ToolDescriptor::name).containsExactlyInAnyOrder(
                "get_patient_context",
                "get_outpatient_history",
                "get_active_orders",
                "get_diagnostic_results",
                "get_drug_info",
                "validate_emr_draft",
                "propose_emr_archive",
                "archive_emr_record",
                "get_bed_candidates"
        );
        assertThat(tools).allSatisfy(tool -> assertThat(tool.inputSchema().get("type")).isEqualTo("object"));
        ToolDescriptor commit = tools.stream().filter(tool -> "archive_emr_record".equals(tool.name())).findFirst().orElseThrow();
        assertThat(commit.mode()).isEqualTo("WRITE_COMMIT");
        assertThat(commit.requiresConfirmation()).isTrue();
        ToolDescriptor read = tools.stream().filter(tool -> "get_patient_context".equals(tool.name())).findFirst().orElseThrow();
        assertThat(read.requiresConfirmation()).isFalse();
    }
}
