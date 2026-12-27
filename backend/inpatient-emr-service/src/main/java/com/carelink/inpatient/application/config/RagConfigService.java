package com.carelink.inpatient.application.config;

import com.carelink.inpatient.application.common.PersistenceFailures;

import com.carelink.inpatient.application.common.ConfigJson;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.config.AdvancedConfigModels.RagKnowledgeDocRequest;
import com.carelink.inpatient.application.config.AdvancedConfigModels.RagKnowledgeDocView;
import com.carelink.inpatient.application.config.AdvancedConfigModels.RagSkillRequest;
import com.carelink.inpatient.application.config.AdvancedConfigModels.RagSkillView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.FilePort;
import com.carelink.inpatient.infrastructure.persistence.entity.RagKnowledgeDocEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RagSkillEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.RagKnowledgeDocMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RagSkillMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 模块 I RAG 配置：I-21～I-23 知识库文档（仅受控 fileId，严禁 storageUri），I-24～I-26 Skill 路由策略。
 */
@Service
public class RagConfigService {

    private static final Set<String> DOC_SOURCE_TYPES = Set.of("GUIDELINE", "DRUG_KB", "QC_RULE");
    private static final Set<String> DOC_STATUSES = Set.of("DRAFT", "ACTIVE", "DEPRECATED");
    private static final Set<String> SKILL_STATUSES = Set.of("ACTIVE", "DISABLED");

    private final RagKnowledgeDocMapper docMapper;
    private final RagSkillMapper skillMapper;
    private final FilePort filePort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public RagConfigService(
            RagKnowledgeDocMapper docMapper,
            RagSkillMapper skillMapper,
            FilePort filePort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this.docMapper = docMapper;
        this.skillMapper = skillMapper;
        this.filePort = filePort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public List<RagKnowledgeDocView> listRagDocs(String sourceType, String status) {
        ActorContext.requireStaff();
        flush();
        LambdaQueryWrapper<RagKnowledgeDocEntity> query = new LambdaQueryWrapper<RagKnowledgeDocEntity>()
                .orderByAsc(RagKnowledgeDocEntity::getDocCode)
                .orderByAsc(RagKnowledgeDocEntity::getVersion)
                .orderByAsc(RagKnowledgeDocEntity::getId);
        String type = ConfigChecks.optional(sourceType);
        String state = ConfigChecks.optional(status);
        if (type != null) {
            query.eq(RagKnowledgeDocEntity::getSourceType, type);
        }
        if (state != null) {
            query.eq(RagKnowledgeDocEntity::getStatus, state);
        }
        return docMapper.selectList(query).stream().map(this::toDocView).toList();
    }

    public RagKnowledgeDocView createRagDoc(String idempotencyKey, RagKnowledgeDocRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN);
        DocSpec spec = validateDocRequest(command);
        return idempotencyGuard.execute(
                actor.userId(),
                "I-22:" + spec.docCode() + ":" + spec.version(),
                idempotencyKey,
                ConfigChecks.canonical(objectMapper, command),
                () -> {
                    validateFileReference(spec.fileId(), spec.docCode());
                    return write(() -> insertDoc(actor, spec));
                }
        );
    }

    public RagKnowledgeDocView updateRagDoc(String docId, String idempotencyKey, RagKnowledgeDocRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN);
        long id = ConfigChecks.requiredId(docId, "文档编号");
        DocSpec spec = validateDocRequest(command);
        return idempotencyGuard.execute(
                actor.userId(),
                "I-23:" + id,
                idempotencyKey,
                ConfigChecks.canonical(objectMapper, command),
                () -> {
                    RagKnowledgeDocEntity existing = docMapper.selectById(id);
                    if (existing == null) {
                        throw new DomainExceptions.ResourceNotFoundException("知识文档不存在");
                    }
                    validateFileReference(spec.fileId(), spec.docCode());
                    return write(() -> updateDoc(actor, existing, spec));
                }
        );
    }

    public List<RagSkillView> listRagSkills() {
        ActorContext.requireStaff();
        flush();
        return skillMapper.selectList(new LambdaQueryWrapper<RagSkillEntity>()
                        .orderByAsc(RagSkillEntity::getSkillCode)
                        .orderByAsc(RagSkillEntity::getId))
                .stream()
                .map(this::toSkillView)
                .toList();
    }

    public RagSkillView createRagSkill(String idempotencyKey, RagSkillRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN);
        SkillSpec spec = validateSkillRequest(command);
        return idempotencyGuard.execute(
                actor.userId(),
                "I-25:" + spec.skillCode(),
                idempotencyKey,
                ConfigChecks.canonical(objectMapper, command),
                () -> write(() -> insertSkill(actor, spec))
        );
    }

    public RagSkillView updateRagSkill(String skillId, String idempotencyKey, RagSkillRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN);
        long id = ConfigChecks.requiredId(skillId, "Skill 编号");
        SkillSpec spec = validateSkillRequest(command);
        return idempotencyGuard.execute(
                actor.userId(),
                "I-26:" + id,
                idempotencyKey,
                ConfigChecks.canonical(objectMapper, command),
                () -> {
                    RagSkillEntity existing = skillMapper.selectById(id);
                    if (existing == null) {
                        throw new DomainExceptions.ResourceNotFoundException("RAG Skill 不存在");
                    }
                    return write(() -> updateSkill(actor, existing, spec));
                }
        );
    }

    private RagKnowledgeDocView insertDoc(AuthenticatedActor actor, DocSpec spec) {
        flush();
        LocalDateTime now = now();
        Long actorId = ConfigChecks.actorId(actor);
        RagKnowledgeDocEntity entity = new RagKnowledgeDocEntity();
        entity.setDocCode(spec.docCode());
        entity.setDocTitle(spec.docTitle());
        entity.setSourceType(spec.sourceType());
        entity.setVersion(spec.version());
        entity.setAbstractText(spec.abstractText());
        entity.setDepartmentScope(spec.departmentScope());
        entity.setIcdCodesJson(jsonStringArray(spec.icdCodes()));
        entity.setRiskTagsJson(jsonStringArray(spec.riskTags()));
        entity.setAuthorityScore(spec.authorityScore());
        entity.setOwnerDept(spec.ownerDept());
        entity.setFileId(spec.fileId());
        entity.setChromaCollection(spec.chromaCollection());
        entity.setChunkCount(0);
        entity.setStatus(spec.status());
        entity.setUploadedBy(actorId);
        entity.setMaintainedBy(actorId);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        PersistenceFailures.insert(() -> docMapper.insert(entity), "文档编码与版本已存在");
        return toDocView(docMapper.selectById(entity.getId()));
    }

    private RagKnowledgeDocView updateDoc(AuthenticatedActor actor, RagKnowledgeDocEntity existing, DocSpec spec) {
        flush();
        LocalDateTime now = now();
        Long actorId = ConfigChecks.actorId(actor);
        PersistenceFailures.update(() -> docMapper.update(null, new LambdaUpdateWrapper<RagKnowledgeDocEntity>()
                .eq(RagKnowledgeDocEntity::getId, existing.getId())
                .set(RagKnowledgeDocEntity::getDocCode, spec.docCode())
                .set(RagKnowledgeDocEntity::getDocTitle, spec.docTitle())
                .set(RagKnowledgeDocEntity::getSourceType, spec.sourceType())
                .set(RagKnowledgeDocEntity::getVersion, spec.version())
                .set(RagKnowledgeDocEntity::getAbstractText, spec.abstractText())
                .set(RagKnowledgeDocEntity::getDepartmentScope, spec.departmentScope())
                .set(RagKnowledgeDocEntity::getIcdCodesJson, jsonStringArray(spec.icdCodes()))
                .set(RagKnowledgeDocEntity::getRiskTagsJson, jsonStringArray(spec.riskTags()))
                .set(RagKnowledgeDocEntity::getAuthorityScore, spec.authorityScore())
                .set(RagKnowledgeDocEntity::getOwnerDept, spec.ownerDept())
                .set(RagKnowledgeDocEntity::getFileId, spec.fileId())
                .set(RagKnowledgeDocEntity::getChromaCollection, spec.chromaCollection())
                .set(RagKnowledgeDocEntity::getStatus, spec.status())
                .set(RagKnowledgeDocEntity::getMaintainedBy, actorId)
                .set(RagKnowledgeDocEntity::getUpdatedAt, now)), "文档编码与版本已存在");
        return toDocView(docMapper.selectById(existing.getId()));
    }

    private RagSkillView insertSkill(AuthenticatedActor actor, SkillSpec spec) {
        flush();
        LocalDateTime now = now();
        Long actorId = ConfigChecks.actorId(actor);
        RagSkillEntity entity = new RagSkillEntity();
        entity.setSkillCode(spec.skillCode());
        entity.setSkillName(spec.skillName());
        entity.setAbstractText(spec.abstractText());
        entity.setTriggerKeywordsJson(jsonStringArray(spec.triggerKeywords()));
        entity.setRagScopeJson(ConfigJson.write(objectMapper, spec.ragScope()));
        entity.setTopK(spec.topK());
        entity.setMinScore(spec.minScore());
        entity.setStatus(spec.status());
        entity.setMaintainedBy(actorId);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        PersistenceFailures.insert(() -> skillMapper.insert(entity), "Skill 编码已存在");
        return toSkillView(skillMapper.selectById(entity.getId()));
    }

    private RagSkillView updateSkill(AuthenticatedActor actor, RagSkillEntity existing, SkillSpec spec) {
        flush();
        LocalDateTime now = now();
        Long actorId = ConfigChecks.actorId(actor);
        PersistenceFailures.update(() -> skillMapper.update(null, new LambdaUpdateWrapper<RagSkillEntity>()
                .eq(RagSkillEntity::getId, existing.getId())
                .set(RagSkillEntity::getSkillCode, spec.skillCode())
                .set(RagSkillEntity::getSkillName, spec.skillName())
                .set(RagSkillEntity::getAbstractText, spec.abstractText())
                .set(RagSkillEntity::getTriggerKeywordsJson, jsonStringArray(spec.triggerKeywords()))
                .set(RagSkillEntity::getRagScopeJson, ConfigJson.write(objectMapper, spec.ragScope()))
                .set(RagSkillEntity::getTopK, spec.topK())
                .set(RagSkillEntity::getMinScore, spec.minScore())
                .set(RagSkillEntity::getStatus, spec.status())
                .set(RagSkillEntity::getMaintainedBy, actorId)
                .set(RagSkillEntity::getUpdatedAt, now)), "Skill 编码已存在");
        return toSkillView(skillMapper.selectById(existing.getId()));
    }

    private void validateFileReference(Long fileId, String docCode) {
        if (fileId == null) {
            return;
        }
        FilePort.FileMeta meta;
        try {
            meta = filePort.getFileMeta(Long.toString(fileId), FilePort.BIZ_RAG_DOCUMENT, docCode);
        } catch (InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("受控文件服务不可用", ex);
        }
        if (meta == null) {
            throw new DomainExceptions.ResourceNotFoundException("受控文件不存在");
        }
        if (!FilePort.BIZ_RAG_DOCUMENT.equals(meta.bizType()) || !docCode.equals(meta.bizId())) {
            throw new DomainExceptions.AccessDeniedForResourceException("受控文件与知识文档不匹配");
        }
    }

    private DocSpec validateDocRequest(RagKnowledgeDocRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("知识文档不能为空");
        }
        String docCode = required(command.docCode(), "文档编码", 64);
        String docTitle = required(command.docTitle(), "文档标题", 255);
        String sourceType = ConfigChecks.oneOf(command.sourceType(), DOC_SOURCE_TYPES, "文档来源类型");
        String version = required(command.version(), "文档版本", 32);
        String abstractText = required(command.abstractText(), "文档摘要", 1000);
        String departmentScope = optional(command.departmentScope(), "适用科室", 128);
        List<String> icdCodes = cleanList(command.icdCodes());
        List<String> riskTags = cleanList(command.riskTags());
        BigDecimal authorityScore = score(command.authorityScore(), "权威度", true);
        String ownerDept = required(command.ownerDept(), "维护科室", 64);
        Long fileId = null;
        String rawFileId = ConfigChecks.optional(command.fileId());
        if (rawFileId != null) {
            fileId = positiveId(rawFileId, "受控文件编号");
        }
        String chromaCollection = optional(command.chromaCollection(), "Chroma 集合", 64);
        String status = ConfigChecks.oneOf(command.status(), DOC_STATUSES, "文档状态");
        return new DocSpec(
                docCode, docTitle, sourceType, version, abstractText, departmentScope,
                icdCodes, riskTags, authorityScore, ownerDept, fileId, chromaCollection, status
        );
    }

    private SkillSpec validateSkillRequest(RagSkillRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("RAG Skill 不能为空");
        }
        String skillCode = required(command.skillCode(), "Skill 编码", 64);
        String skillName = required(command.skillName(), "Skill 名称", 128);
        String abstractText = required(command.abstractText(), "Skill 摘要", 1000);
        if (command.triggerKeywords() == null) {
            throw new DomainExceptions.ValidationException("触发关键词不能为空");
        }
        Set<String> keywords = new LinkedHashSet<>();
        for (String keyword : command.triggerKeywords()) {
            if (keyword != null && !keyword.isBlank()) {
                keywords.add(keyword.trim());
            }
        }
        if (keywords.isEmpty()) {
            throw new DomainExceptions.ValidationException("触发关键词至少需要一个非空关键词");
        }
        JsonNode scope = command.ragScope();
        if (scope == null || scope.isNull() || (!scope.isArray() && !scope.isObject()) || scope.size() == 0) {
            throw new DomainExceptions.ValidationException("检索范围必须为非空 JSON 数组或对象");
        }
        int topK;
        if (command.topK() == null) {
            topK = 5;
        } else if (command.topK() < 1 || command.topK() > 50) {
            throw new DomainExceptions.ValidationException("topK 必须在 1 到 50 之间");
        } else {
            topK = command.topK();
        }
        BigDecimal minScore = score(command.minScore(), "最低阈值", false);
        String status = ConfigChecks.oneOf(command.status(), SKILL_STATUSES, "Skill 状态");
        return new SkillSpec(skillCode, skillName, abstractText, List.copyOf(keywords), scope, topK, minScore, status);
    }

    private BigDecimal score(BigDecimal value, String label, boolean required) {
        if (value == null) {
            if (required) {
                throw new DomainExceptions.ValidationException(label + "不能为空");
            }
            return null;
        }
        if (value.compareTo(BigDecimal.ZERO) < 0 || value.compareTo(BigDecimal.ONE) > 0) {
            throw new DomainExceptions.ValidationException(label + "必须在 0 到 1 之间");
        }
        if (value.scale() > 3) {
            throw new DomainExceptions.ValidationException(label + "最多保留 3 位小数");
        }
        return value.setScale(3, RoundingMode.UNNECESSARY);
    }

    private static String required(String raw, String label, int maxLength) {
        String value = ConfigChecks.required(raw, label);
        if (value.length() > maxLength) {
            throw new DomainExceptions.ValidationException(label + "不能超过 " + maxLength + " 个字符");
        }
        return value;
    }

    private static String optional(String raw, String label, int maxLength) {
        String value = ConfigChecks.optional(raw);
        if (value != null && value.length() > maxLength) {
            throw new DomainExceptions.ValidationException(label + "不能超过 " + maxLength + " 个字符");
        }
        return value;
    }

    private static List<String> cleanList(List<String> raw) {
        if (raw == null) {
            return null;
        }
        List<String> values = new ArrayList<>();
        for (String item : raw) {
            if (item != null && !item.isBlank()) {
                values.add(item.trim());
            }
        }
        return List.copyOf(values);
    }

    private static long positiveId(String raw, String label) {
        long value;
        try {
            value = Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "格式错误");
        }
        if (value <= 0) {
            throw new DomainExceptions.ValidationException(label + "必须为正整数");
        }
        return value;
    }

    private String jsonStringArray(List<String> values) {
        if (values == null) {
            return null;
        }
        ArrayNode array = objectMapper.createArrayNode();
        values.forEach(array::add);
        return ConfigJson.write(objectMapper, array);
    }

    private List<String> parseStringList(String raw) {
        JsonNode node = ConfigJson.read(objectMapper, raw);
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            if (item != null && item.isValueNode()) {
                String text = item.asText();
                if (!text.isBlank()) {
                    values.add(text.trim());
                }
            }
        }
        return List.copyOf(values);
    }

    private RagKnowledgeDocView toDocView(RagKnowledgeDocEntity entity) {
        return new RagKnowledgeDocView(
                ConfigChecks.idText(entity.getId()),
                entity.getDocCode(),
                entity.getDocTitle(),
                entity.getSourceType(),
                entity.getVersion(),
                entity.getAbstractText(),
                entity.getDepartmentScope(),
                parseStringList(entity.getIcdCodesJson()),
                parseStringList(entity.getRiskTagsJson()),
                entity.getAuthorityScore() == null ? null : entity.getAuthorityScore().setScale(3, RoundingMode.HALF_UP),
                entity.getOwnerDept(),
                ConfigChecks.idText(entity.getFileId()),
                entity.getChromaCollection(),
                entity.getChunkCount() == null ? 0 : entity.getChunkCount(),
                entity.getStatus(),
                ConfigChecks.idText(entity.getUploadedBy()),
                ConfigChecks.idText(entity.getMaintainedBy()),
                ConfigChecks.utc(entity.getCreatedAt()),
                ConfigChecks.utc(entity.getUpdatedAt())
        );
    }

    private RagSkillView toSkillView(RagSkillEntity entity) {
        return new RagSkillView(
                ConfigChecks.idText(entity.getId()),
                entity.getSkillCode(),
                entity.getSkillName(),
                entity.getAbstractText(),
                parseStringList(entity.getTriggerKeywordsJson()),
                ConfigJson.read(objectMapper, entity.getRagScopeJson()),
                entity.getTopK() == null ? 5 : entity.getTopK(),
                entity.getMinScore() == null ? null : entity.getMinScore().setScale(3, RoundingMode.HALF_UP),
                entity.getStatus(),
                ConfigChecks.idText(entity.getMaintainedBy()),
                ConfigChecks.utc(entity.getCreatedAt()),
                ConfigChecks.utc(entity.getUpdatedAt())
        );
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
    }

    private <T> T write(Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) {
            throw new IllegalStateException("写入事务没有返回结果");
        }
        return result;
    }

    private void flush() {
        sqlSession.flushStatements();
        sqlSession.clearCache();
    }

    private record DocSpec(
            String docCode,
            String docTitle,
            String sourceType,
            String version,
            String abstractText,
            String departmentScope,
            List<String> icdCodes,
            List<String> riskTags,
            BigDecimal authorityScore,
            String ownerDept,
            Long fileId,
            String chromaCollection,
            String status
    ) {
    }

    private record SkillSpec(
            String skillCode,
            String skillName,
            String abstractText,
            List<String> triggerKeywords,
            JsonNode ragScope,
            int topK,
            BigDecimal minScore,
            String status
    ) {
    }
}
