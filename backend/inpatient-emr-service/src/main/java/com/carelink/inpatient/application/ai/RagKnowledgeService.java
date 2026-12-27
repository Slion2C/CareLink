package com.carelink.inpatient.application.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.carelink.inpatient.application.ai.RagRanking.Doc;
import com.carelink.inpatient.application.ai.RagRanking.HistoryHit;
import com.carelink.inpatient.application.ai.RagRanking.Retrieval;
import com.carelink.inpatient.application.ai.RagRanking.Skill;
import com.carelink.inpatient.application.common.ConfigJson;
import com.carelink.inpatient.application.emr.EmrRecordOrdering;
import com.carelink.inpatient.infrastructure.cache.CacheGateway;
import com.carelink.inpatient.infrastructure.cache.CacheProperties;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RagKnowledgeDocEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RagSkillEntity;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RagKnowledgeDocMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RagSkillMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Service
public class RagKnowledgeService {

    private final RagKnowledgeDocMapper docMapper;
    private final RagSkillMapper skillMapper;
    private final EmrRecordRepository emrRecordRepository;
    private final EmrRecordVersionMapper versionMapper;
    private final ObjectMapper objectMapper;
    private final long timeoutMs;
    private final CacheGateway cacheGateway;
    private final CacheProperties cacheProperties;

    @Autowired
    public RagKnowledgeService(
            RagKnowledgeDocMapper docMapper,
            RagSkillMapper skillMapper,
            EmrRecordRepository emrRecordRepository,
            EmrRecordVersionMapper versionMapper,
            ObjectMapper objectMapper,
            @Value("${carelink.ai.rag-timeout-ms:1500}") long timeoutMs,
            CacheGateway cacheGateway,
            CacheProperties cacheProperties
    ) {
        this.docMapper = docMapper;
        this.skillMapper = skillMapper;
        this.emrRecordRepository = emrRecordRepository;
        this.versionMapper = versionMapper;
        this.objectMapper = objectMapper;
        this.timeoutMs = timeoutMs;
        this.cacheGateway = cacheGateway;
        this.cacheProperties = cacheProperties;
    }

    public RagKnowledgeService(
            RagKnowledgeDocMapper docMapper,
            RagSkillMapper skillMapper,
            EmrRecordRepository emrRecordRepository,
            EmrRecordVersionMapper versionMapper,
            ObjectMapper objectMapper,
            @Value("${carelink.ai.rag-timeout-ms:1500}") long timeoutMs
    ) {
        this.docMapper = docMapper;
        this.skillMapper = skillMapper;
        this.emrRecordRepository = emrRecordRepository;
        this.versionMapper = versionMapper;
        this.objectMapper = objectMapper;
        this.timeoutMs = timeoutMs;
        this.cacheGateway = CacheGateway.disabled(objectMapper);
        this.cacheProperties = new CacheProperties();
    }

    public Retrieval retrieve(String query, Long patientId, Long encounterId) {
        long started = System.nanoTime();
        List<HistoryHit> history = patientHistory(patientId, encounterId);
        if (timedOut(started)) {
            return RagRanking.timeout(history);
        }
        List<Doc> docs = loadDocs();
        List<Skill> skills = loadSkills();
        Retrieval ranked = RagRanking.rank(query, docs, skills, history);
        if (timedOut(started)) {
            return RagRanking.timeout(history);
        }
        return ranked;
    }

    private boolean timedOut(long started) {
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        return timeoutMs <= 0 || elapsed > timeoutMs;
    }

    /**
     * RAG 知识语料走 Redis cache-aside（TTL + RagConfigService 写时失效，见 ReferenceDataCacheAspect）；
     * 只缓存规范文档/技能语料，含患者病史摘录的 Retrieval 结果不入 Redis。
     * Redis 不可用时 CacheGateway 降级直查，不影响检索正确性。
     */
    private List<Doc> loadDocs() {
        return cacheGateway.getOrLoad("rag:corpus-docs", "ACTIVE",
                objectMapper.getTypeFactory().constructType(new TypeReference<List<Doc>>() { }),
                cacheProperties.getRagTtl(), this::loadDocsFromDb);
    }

    private List<Doc> loadDocsFromDb() {
        List<RagKnowledgeDocEntity> rows = docMapper.selectList(new LambdaQueryWrapper<RagKnowledgeDocEntity>()
                .eq(RagKnowledgeDocEntity::getStatus, "ACTIVE"));
        List<Doc> docs = new ArrayList<>();
        for (RagKnowledgeDocEntity row : rows) {
            List<String> tags = new ArrayList<>();
            tags.addAll(texts(row.getRiskTagsJson()));
            tags.addAll(texts(row.getIcdCodesJson()));
            double authority = row.getAuthorityScore() == null ? 0.9d : row.getAuthorityScore().doubleValue();
            docs.add(new Doc(
                    row.getDocCode(),
                    row.getDocTitle(),
                    row.getAbstractText(),
                    row.getSourceType(),
                    row.getVersion(),
                    authority,
                    tags
            ));
        }
        return docs;
    }

    private List<Skill> loadSkills() {
        return cacheGateway.getOrLoad("rag:corpus-skills", "ACTIVE",
                objectMapper.getTypeFactory().constructType(new TypeReference<List<Skill>>() { }),
                cacheProperties.getRagTtl(), this::loadSkillsFromDb);
    }

    private List<Skill> loadSkillsFromDb() {
        List<RagSkillEntity> rows = skillMapper.selectList(new LambdaQueryWrapper<RagSkillEntity>()
                .eq(RagSkillEntity::getStatus, "ACTIVE"));
        List<Skill> skills = new ArrayList<>();
        for (RagSkillEntity row : rows) {
            Double min = row.getMinScore() == null ? null : row.getMinScore().doubleValue();
            int topK = row.getTopK() == null ? 5 : row.getTopK();
            skills.add(new Skill(row.getSkillCode(), texts(row.getTriggerKeywordsJson()), texts(row.getRagScopeJson()), min, topK));
        }
        return skills;
    }

    private List<HistoryHit> patientHistory(Long patientId, Long encounterId) {
        if (patientId == null) {
            return List.of();
        }
        // RAG 病史候选先按临床序取最近 5 份；相关性排序在 RagRanking，同分仍按临床序兜底。
        List<EmrRecordEntity> records = emrRecordRepository.selectList(EmrRecordOrdering.applyOrder(
                        new QueryWrapper<EmrRecordEntity>()
                                .eq("patient_id", patientId)
                                .ne("status", "VOID"))
                .last("LIMIT 5"));
        List<HistoryHit> hits = new ArrayList<>();
        for (EmrRecordEntity record : records) {
            if (encounterId != null && encounterId.equals(record.getEncounterId()) && record.getCurrentVersionId() == null) {
                continue;
            }
            String excerpt = record.getTitle() == null ? "" : record.getTitle();
            if (record.getCurrentVersionId() != null) {
                EmrRecordVersionEntity version = versionMapper.selectById(record.getCurrentVersionId());
                if (version != null && version.getPlainText() != null && !version.getPlainText().isBlank()) {
                    excerpt = version.getPlainText();
                }
            }
            if (excerpt.length() > 180) {
                excerpt = excerpt.substring(0, 180);
            }
            hits.add(new HistoryHit("EMR_RECORD", Long.toString(record.getId()), excerpt, 1d,
                    record.getRecordDate(), record.getRecordType(), record.getRecordSeq()));
        }
        return hits;
    }

    private List<String> texts(String raw) {
        JsonNode node = ConfigJson.read(objectMapper, raw);
        if (node == null) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        if (node.isArray()) {
            collectTexts(node, values);
            return List.copyOf(values);
        }
        if (node.isObject()) {
            // 06 规范对象形态 ragScope：{"sourceTypes":["GUIDELINE"], ...}，兼容 scopes / types 别名。
            for (String field : List.of("sourceTypes", "scopes", "types")) {
                JsonNode array = node.get(field);
                if (array != null && array.isArray()) {
                    collectTexts(array, values);
                }
            }
            return List.copyOf(values);
        }
        return List.of();
    }

    private static void collectTexts(JsonNode array, List<String> values) {
        for (JsonNode item : array) {
            if (item != null && item.isValueNode()) {
                String text = item.asText();
                if (!text.isBlank()) {
                    String trimmed = text.trim();
                    if (!values.contains(trimmed)) {
                        values.add(trimmed);
                    }
                }
            }
        }
    }
}
