package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.emr.EmrCommandService;
import com.carelink.inpatient.application.nursing.NursingCommandService;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 聊天内确认低风险动作的执行端：令牌一次性，服务端重新校验后才落库。 */
@Service
class AssistantConfirmActionService {

    private static final Logger log = LoggerFactory.getLogger(AssistantConfirmActionService.class);

    private final AssistantConfirmStore confirmStore;
    private final NursingCommandService nursingCommands;
    private final EmrCommandService emrCommands;
    private final JdbcTemplate jdbc;
    private final AssistantAuditSupport auditSupport;
    private com.carelink.inpatient.application.common.AuditRecorder auditRecorder =
            com.carelink.inpatient.application.common.AuditRecorder.noop();

    AssistantConfirmActionService(AssistantConfirmStore confirmStore,
                                  NursingCommandService nursingCommands,
                                  EmrCommandService emrCommands,
                                  JdbcTemplate jdbc,
                                  AssistantAuditSupport auditSupport) {
        this.confirmStore = confirmStore;
        this.nursingCommands = nursingCommands;
        this.emrCommands = emrCommands;
        this.jdbc = jdbc;
        this.auditSupport = auditSupport;
    }

    String issueConfirmToken(AuthenticatedActor actor, String kind, Map<String, String> params) {
        return confirmStore.issue(actor, kind, params);
    }

    /** 聊天内确认低风险动作（派工指派/质控退回）：令牌一次性，服务端重新校验。 */
    /** 关键写操作审计（可选注入：手动构造的单测可缺省，生产由 Spring 注入；审计失败不阻断主流程）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAuditRecorder(com.carelink.inpatient.application.common.AuditRecorder auditRecorder) {
        this.auditRecorder = auditRecorder;
    }

    AssistantChatService.ConfirmResult confirmAction(String token, String editedReason) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        if (actor.isOutpatientWorkstation()) {
            String blockedMessage = "当前为门诊医生工作站，不支持执行住院快捷动作。";
            auditSupport.audit(actor, "confirm_blocked", "门诊工作站快捷确认", blockedMessage, 0, "FAILED");
            return new AssistantChatService.ConfirmResult(false, blockedMessage);
        }
        AssistantConfirmStore.ClaimOutcome claim = confirmStore.claim(token, actor.userId());
        if (claim.status() == AssistantConfirmStore.ClaimStatus.NOT_FOUND_OR_EXPIRED) {
            return new AssistantChatService.ConfirmResult(false, "确认已失效，请重新发起。");
        }
        if (claim.status() == AssistantConfirmStore.ClaimStatus.ALREADY_CLAIMED) {
            return new AssistantChatService.ConfirmResult(false, "该动作已确认过，不重复执行。");
        }
        AssistantConfirmStore.PendingConfirm pending = claim.pending();
        try {
            AssistantChatService.ConfirmResult result = switch (pending.kind()) {
                case "nurse-assign" -> {
                    var task = nursingCommands.assign(pending.params().get("taskId"),
                            "ac-" + com.carelink.inpatient.application.common.ConfirmTokenHasher.hash(token).substring(0, 40),
                            new com.carelink.inpatient.application.nursing.NursingModels.TaskAssignRequest(
                                    pending.params().get("nurseId"),
                                    pending.params().getOrDefault("shiftCode", "DAY"),
                                    pending.params().get("comment"),
                                    Long.valueOf(pending.params().get("version"))));
                    yield new AssistantChatService.ConfirmResult(true, "已分派给 "
                            + (task.assignedNurseName() == null ? "责任护士" : task.assignedNurseName()) + "。");
                }
                case "qc-return" -> {
                    String reason = editedReason == null || editedReason.isBlank()
                            ? pending.params().get("reason") : editedReason.trim();
                    emrCommands.qcReturn(pending.params().get("recordId"),
                            "ac-" + com.carelink.inpatient.application.common.ConfirmTokenHasher.hash(token).substring(0, 40),
                            new com.carelink.inpatient.application.emr.EmrModels.ReasonRequest(
                                    reason, Long.valueOf(pending.params().get("version")),
                                    pending.params().get("expectedStatus")));
                    yield new AssistantChatService.ConfirmResult(true, "已质控退回，退回原因：" + reason);
                }
                case "emr-draft" -> AssistantEmrDraftSupport.commitDraft(
                        actor, token, pending.params(), editedReason, jdbc, emrCommands);
                default -> throw new IllegalStateException("未知动作");
            };
            confirmStore.markSucceeded(token);
            auditRecorder.record("ASSISTANT_CONFIRM", "ASSISTANT_ACTION", pending.kind());
            auditSupport.audit(actor, "confirm_" + pending.kind(),
                    "聊天内确认：" + pending.params().getOrDefault("summary", pending.kind()),
                    result.message(), 0, "SUCCEEDED");
            return result;
        } catch (RuntimeException ex) {
            confirmStore.release(token);
            log.warn("assistant confirm action failed kind={} error={}", pending.kind(), ex.getClass().getSimpleName());
            String safeMessage;
            if (ex instanceof InpatientException) {
                String businessMessage = ex.getMessage();
                safeMessage = businessMessage == null || businessMessage.isBlank()
                        ? AssistantChatService.SAFE_ACTION_FAILED_MESSAGE
                        : "执行失败：" + businessMessage;
            } else {
                safeMessage = AssistantChatService.SAFE_ACTION_FAILED_MESSAGE;
            }
            auditSupport.audit(actor, "confirm_" + pending.kind(),
                    "聊天内确认：" + pending.params().getOrDefault("summary", pending.kind()), safeMessage, 0,
                    "FAILED");
            return new AssistantChatService.ConfirmResult(false, safeMessage);
        }
    }
}
