package com.carelink.inpatient.application.consultation;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.admission.AdmissionRules;
import com.carelink.inpatient.application.config.PersistenceFailures;
import com.carelink.inpatient.application.consultation.ConsultationModels.ConsultationSaveRequest;
import com.carelink.inpatient.application.consultation.ConsultationModels.ConsultationView;
import com.carelink.inpatient.application.consultation.ConsultationRules.Fields;
import com.carelink.inpatient.application.emr.EmrIds;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort.RegistrationSummary;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ConsultationRecordMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

@Service
public class ConsultationCommandService {

    private final ConsultationRecordMapper consultationMapper;
    private final ConsultationAccess access;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final String nodeToken;
    private final AtomicInteger sequences = new AtomicInteger();

    public ConsultationCommandService(
            ConsultationRecordMapper consultationMapper,
            ConsultationAccess access,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this.consultationMapper = consultationMapper;
        this.access = access;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.nodeToken = AdmissionRules.nodeToken(new SecureRandom());
    }

    public ConsultationView saveOutpatient(String registrationId, String idempotencyKey, ConsultationSaveRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        Fields fields = ConsultationRules.fields(command);
        long registrationKey = EmrIds.parse(registrationId, "挂号单编号");
        return idempotencyGuard.execute(actor.userId(), "M-02:" + registrationKey, idempotencyKey, json(command), () -> {
            RegistrationSummary summary = access.requireRegistration(Long.toString(registrationKey));
            access.assertRegistrationOpen(summary);
            StaffPort.DoctorBrief doctor = access.assertOutpatientDoctor(actor, summary);
            long patientId = EmrIds.parse(summary.patientId(), "患者编号");
            long departmentId = EmrIds.parse(summary.departmentId(), "挂号科室");
            long doctorId = EmrIds.parse(doctor.doctorId(), "医生编号");
            return write(() -> saveExistingOrCreate(
                    actor,
                    fields,
                    () -> lockByRegistration(registrationKey),
                    () -> newRow(actor, ConsultationRules.OUTPATIENT, null, registrationKey, patientId, doctorId, departmentId, fields)
            ));
        });
    }

    public ConsultationView saveInpatient(String encounterId, String idempotencyKey, ConsultationSaveRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        Fields fields = ConsultationRules.fields(command);
        long encounterKey = EmrIds.parse(encounterId, "住院编号");
        return idempotencyGuard.execute(actor.userId(), "M-04:" + encounterKey, idempotencyKey, json(command), () -> {
            InpatientEncounterEntity encounter = access.requireInpatient(actor, encounterKey);
            StaffPort.DoctorBrief doctor = access.assertResponsible(actor, encounter);
            if (encounter.getPatientId() == null || encounter.getAdmittingDepartmentId() == null) {
                throw new DomainExceptions.StateConflictException("住院记录缺少患者或科室");
            }
            long doctorId = EmrIds.parse(doctor.doctorId(), "医生编号");
            return write(() -> saveExistingOrCreate(
                    actor,
                    fields,
                    () -> lockByEncounter(encounterKey),
                    () -> newRow(
                            actor,
                            ConsultationRules.INPATIENT,
                            encounter.getId(),
                            null,
                            encounter.getPatientId(),
                            doctorId,
                            encounter.getAdmittingDepartmentId(),
                            fields
                    )
            ));
        });
    }

    private ConsultationView saveExistingOrCreate(
            AuthenticatedActor actor,
            Fields fields,
            Supplier<ConsultationRecordEntity> loader,
            Supplier<ConsultationRecordEntity> creator
    ) {
        sqlSession.clearCache();
        ConsultationRecordEntity existing = loader.get();
        if (existing == null) {
            ConsultationRules.requireCreateVersion(fields.version());
            ConsultationRecordEntity created = creator.get();
            insertNumbered(created);
            return ConsultationRules.view(reload(created.getId()));
        }
        ConsultationRules.assertEditable(existing.getStatus());
        ConsultationRules.requireUpdateVersion(existing.getVersion(), fields.version());
        apply(existing, fields, EmrIds.actorId(actor));
        PersistenceFailures.update(() -> consultationMapper.updateById(existing), "问诊记录已存在");
        return ConsultationRules.view(reload(existing.getId()));
    }

    private ConsultationRecordEntity newRow(
            AuthenticatedActor actor,
            String category,
            Long encounterId,
            Long registrationId,
            long patientId,
            long doctorId,
            long departmentId,
            Fields fields
    ) {
        ConsultationRecordEntity row = new ConsultationRecordEntity();
        row.setVersion(0);
        row.setEmrCategory(category);
        row.setEncounterId(encounterId);
        row.setRegistrationId(registrationId);
        row.setPatientId(patientId);
        row.setDoctorId(doctorId);
        row.setDepartmentId(departmentId);
        row.setStatus(ConsultationRules.SAVED);
        apply(row, fields, EmrIds.actorId(actor));
        row.setCreatedBy(EmrIds.actorId(actor));
        return row;
    }

    private static void apply(ConsultationRecordEntity row, Fields fields, long actorId) {
        row.setChiefComplaint(fields.chiefComplaint());
        row.setPresentIllness(fields.presentIllness());
        row.setPastHistory(fields.pastHistory());
        row.setPhysicalExam(fields.physicalExam());
        row.setInitialDiagnosis(fields.initialDiagnosis());
        row.setNote(fields.note());
        row.setUpdatedBy(actorId);
    }

    private void insertNumbered(ConsultationRecordEntity row) {
        DomainExceptions.StateConflictException lastNumber = null;
        Instant issuedAt = clock.instant();
        for (int attempt = 0; attempt < ConsultationRules.NUMBER_ATTEMPTS; attempt++) {
            row.setId(null);
            String number = ConsultationRules.consultationNo(issuedAt, nodeToken, sequences.incrementAndGet());
            row.setConsultationNo(number);
            try {
                int inserted = consultationMapper.insert(row);
                if (inserted != 1) {
                    throw new IllegalStateException("插入没有写入一行");
                }
                return;
            } catch (RuntimeException ex) {
                if (ConsultationRules.numberConflict(ex, number)) {
                    lastNumber = new DomainExceptions.StateConflictException("问诊号冲突");
                    continue;
                }
                if (ConsultationRules.duplicate(ex)) {
                    throw new DomainExceptions.StateConflictException("该挂号或住院记录已有问诊");
                }
                throw ex;
            }
        }
        throw lastNumber == null ? new DomainExceptions.StateConflictException("问诊号冲突") : lastNumber;
    }

    private ConsultationRecordEntity lockByRegistration(long registrationId) {
        List<ConsultationRecordEntity> rows = consultationMapper.selectList(new LambdaQueryWrapper<ConsultationRecordEntity>()
                .eq(ConsultationRecordEntity::getRegistrationId, registrationId)
                .last("FOR UPDATE"));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private ConsultationRecordEntity lockByEncounter(long encounterId) {
        List<ConsultationRecordEntity> rows = consultationMapper.selectList(new LambdaQueryWrapper<ConsultationRecordEntity>()
                .eq(ConsultationRecordEntity::getEncounterId, encounterId)
                .last("FOR UPDATE"));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private ConsultationRecordEntity reload(long id) {
        sqlSession.clearCache();
        ConsultationRecordEntity row = consultationMapper.selectById(id);
        if (row == null) {
            throw new DomainExceptions.ResourceNotFoundException("问诊记录不存在");
        }
        return row;
    }

    private <T> T write(Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) {
            throw new IllegalStateException("写事务没有返回结果");
        }
        return result;
    }

    private String json(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }
}
