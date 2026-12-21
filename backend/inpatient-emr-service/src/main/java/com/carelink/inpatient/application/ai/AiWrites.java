package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.admission.AdmissionRules;
import com.carelink.inpatient.application.config.PersistenceFailures;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

@Component
class AiWrites {

    final ObjectMapper objectMapper;
    final Clock clock;
    private final SqlSession sqlSession;
    private final TransactionTemplate transactionTemplate;

    AiWrites(ObjectMapper objectMapper, Clock clock, SqlSession sqlSession, PlatformTransactionManager transactionManager) {
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.sqlSession = sqlSession;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    LocalDateTime now() {
        return AdmissionRules.utcNow(clock);
    }

    String json(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    void refresh() {
        sqlSession.flushStatements();
        sqlSession.clearCache();
    }

    <T> T write(Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) {
            throw new IllegalStateException("写事务没有返回结果");
        }
        return result;
    }

    static void insert(IntSupplier action, String duplicate) {
        int rows = PersistenceFailures.insert(action, duplicate);
        if (rows != 1) {
            throw new IllegalStateException("插入没有写入一行");
        }
    }
}
