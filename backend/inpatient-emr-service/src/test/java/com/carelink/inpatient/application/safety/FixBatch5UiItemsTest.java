package com.carelink.inpatient.application.safety;

import com.carelink.inpatient.application.ai.AssistantChatService;
import com.carelink.inpatient.application.ai.AssistantSessionStore;
import com.carelink.inpatient.application.common.NaturalOrder;
import com.carelink.inpatient.application.safety.ClinicalSafetyModels.HandoverItem;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.WorkstationMode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 第五批界面小项后端：床号自然序共享实现、助手会话更新时间降序与消息时间戳、
 * 交接班风险优先 + 床号自然序。
 */
class FixBatch5UiItemsTest {

    @Test
    @DisplayName("NaturalOrder：2 床在 10 床前、501-2 在 501-10 前、空值沉底")
    void naturalOrder() {
        List<String> beds = new ArrayList<>(List.of("10床", "2床", "501-10", "501-2", "501-01"));
        beds.sort(NaturalOrder::compare);
        assertThat(beds).containsExactly("2床", "10床", "501-01", "501-2", "501-10");
        List<String> withNull = new ArrayList<>(java.util.Arrays.asList(null, "2床"));
        withNull.sort(NaturalOrder.comparator());
        assertThat(withNull).containsExactly("2床", null);
    }

    @Test
    @DisplayName("助手会话列表按更新时间降序且带 updatedAt，Turn 带 createdAt")
    void assistantSessionsSortedByUpdatedDesc() {
        AssistantSessionStore store = new AssistantSessionStore(new ObjectMapper(), mock(JdbcTemplate.class));
        AuthenticatedActor actor = new AuthenticatedActor(
                "90001", "demo_resident", Set.of(RoleCode.RESIDENT), Set.of("W01"), "1001", "JWT",
                Set.of(), WorkstationMode.INPATIENT);
        AssistantSessionStore.Session older = store.resolveSession(actor, null, null);
        older.title = "旧会话";
        older.updatedAtMillis = 1_700_000_000_000L;
        AssistantSessionStore.Session newer = store.resolveSession(actor, null, null);
        newer.title = "新会话";
        newer.updatedAtMillis = 1_800_000_000_000L;

        List<AssistantChatService.SessionInfo> sessions = store.listSessions(actor);
        assertThat(sessions).hasSize(2);
        assertThat(sessions.get(0).title()).isEqualTo("新会话");
        assertThat(sessions.get(0).updatedAt()).isEqualTo("2027-01-15T08:00:00Z");
        assertThat(sessions.get(1).title()).isEqualTo("旧会话");

        AssistantChatService.Turn turn = new AssistantChatService.Turn("user", "你好");
        assertThat(turn.createdAt()).isNotBlank();
        assertThat(java.time.Instant.parse(turn.createdAt())).isNotNull();
    }

    private static HandoverService.ItemDraft draft(
            String encounterId, String bedCode, String severity,
            List<String> flags, List<String> alerts) {
        return new HandoverService.ItemDraft(
                new HandoverItem(encounterId, "IP-" + encounterId, "患者" + encounterId, bedCode,
                        "s", "b", "a", "r", flags, List.of(), alerts),
                severity, "NONE_KNOWN");
    }

    @Test
    @DisplayName("交接班：危急值/危重在前，其次较重/高风险，组内床号自然序，无床沉底")
    void handoverRiskThenBedOrder() {
        List<HandoverService.ItemDraft> drafts = new ArrayList<>(List.of(
                draft("1", "2床", "STABLE", List.of(), List.of()),
                draft("2", "10床", "STABLE", List.of(), List.of()),
                draft("3", "501-10", "SERIOUS", List.of("病情等级:SERIOUS"), List.of()),
                draft("4", "501-2", "STABLE", List.of(), List.of("危急值[UNACKED] 血钾 6.5")),
                draft("5", null, "STABLE", List.of(), List.of()),
                draft("6", "1床", "CRITICAL", List.of("病情等级:CRITICAL"), List.of())
        ));
        drafts.sort(HandoverService::compareHandoverDrafts);
        assertThat(drafts.stream().map(d -> d.item().encounterId()).toList())
                .containsExactly("6", "4", "3", "1", "2", "5");
        // 组内床号自然序：平稳组 2床(1) 在 10床(2) 前
    }
}
