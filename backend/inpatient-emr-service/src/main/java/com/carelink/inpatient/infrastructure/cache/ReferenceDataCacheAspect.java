package com.carelink.inpatient.infrastructure.cache;

import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.AfterReturning;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Arrays;

/**
 * 参考数据缓存切面：字典/病区/RAG 配置列表与科室、护士展示名走 Redis cache-aside。
 *
 * <p>为什么用切面而不是改各服务：缓存是横切关注点，且并行改动多时避免侵入业务服务签名；
 * 切点全部显式枚举方法，不做包级通配，防止误缓存含患者数据/数据范围的方法。
 *
 * <p>安全边界：
 * <ul>
 *   <li>被缓存的列表方法原本首行 ActorContext.requireStaff()，切面在查缓存前复刻同一校验，
 *       缓存命中不绕过鉴权；这些列表为全局字典、无 actor 数据范围过滤。</li>
 *   <li>床位列表（含占用住院号与病区数据范围）不缓存。</li>
 *   <li>StaffPort 只缓存科室与护士展示名查询（listDepartments/getDepartment/getNurse/listNurses）；
 *       医生档案/身份/门诊资格（getDoctor/getDoctorByUser/getNurseByUser/getUser）参与鉴权判定，
 *       严禁缓存，避免资格撤销后仍被旧缓存放行。</li>
 *   <li>RAG 只缓存知识语料（见 RagKnowledgeService），含患者病史摘录的检索结果不入 Redis。</li>
 * </ul>
 *
 * <p>失效：TTL 兜底 + 写方法成功返回后按命名空间失效。写服务内部用 TransactionTemplate，
 * 方法返回即事务已提交，@AfterReturning 失效不会读到未提交数据；跨组主数据（科室/护士名）
 * 沈组无写入口，靠短 TTL 收敛。
 */
@Aspect
@Component
public class ReferenceDataCacheAspect {

    private final CacheGateway cacheGateway;
    private final CacheProperties properties;
    private final ObjectMapper objectMapper;

    public ReferenceDataCacheAspect(CacheGateway cacheGateway, CacheProperties properties,
                                    ObjectMapper objectMapper) {
        this.cacheGateway = cacheGateway;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    // ---------- 字典/病区/RAG 配置列表（requireStaff 全局字典） ----------

    @Around("execution(* com.carelink.inpatient.application.config.DictionaryConfigService.listRoomTypes())")
    public Object roomTypes(ProceedingJoinPoint joinPoint) throws Throwable {
        return cached(joinPoint, "dict:room-types", properties.getDictionaryTtl(), true);
    }

    @Around("execution(* com.carelink.inpatient.application.config.DictionaryConfigService.listCareLevels())")
    public Object careLevels(ProceedingJoinPoint joinPoint) throws Throwable {
        return cached(joinPoint, "dict:care-levels", properties.getDictionaryTtl(), true);
    }

    @Around("execution(* com.carelink.inpatient.application.config.DictionaryConfigService.listTemplates(..))")
    public Object templates(ProceedingJoinPoint joinPoint) throws Throwable {
        return cached(joinPoint, "dict:templates", properties.getDictionaryTtl(), true);
    }

    @Around("execution(* com.carelink.inpatient.application.config.DictionaryConfigService.listPathways(..))")
    public Object pathways(ProceedingJoinPoint joinPoint) throws Throwable {
        return cached(joinPoint, "dict:pathways", properties.getDictionaryTtl(), true);
    }

    @Around("execution(* com.carelink.inpatient.application.config.WardConfigService.listWards(..))")
    public Object wards(ProceedingJoinPoint joinPoint) throws Throwable {
        return cached(joinPoint, "dict:wards", properties.getDictionaryTtl(), true);
    }

    @Around("execution(* com.carelink.inpatient.application.config.RagConfigService.listRagDocs(..))")
    public Object ragDocs(ProceedingJoinPoint joinPoint) throws Throwable {
        return cached(joinPoint, "dict:rag-docs", properties.getDictionaryTtl(), true);
    }

    @Around("execution(* com.carelink.inpatient.application.config.RagConfigService.listRagSkills())")
    public Object ragSkills(ProceedingJoinPoint joinPoint) throws Throwable {
        return cached(joinPoint, "dict:rag-skills", properties.getDictionaryTtl(), true);
    }

    // ---------- 科室/护士展示名（StaffPort 展示类查询） ----------

    @Around("execution(* com.carelink.inpatient.application.port.StaffPort+.listDepartments(..))")
    public Object departments(ProceedingJoinPoint joinPoint) throws Throwable {
        return cached(joinPoint, "staff:departments", properties.getStaffTtl(), false);
    }

    @Around("execution(* com.carelink.inpatient.application.port.StaffPort+.getDepartment(..))")
    public Object department(ProceedingJoinPoint joinPoint) throws Throwable {
        return cached(joinPoint, "staff:department", properties.getStaffTtl(), false);
    }

    @Around("execution(* com.carelink.inpatient.application.port.StaffPort+.getNurse(..))")
    public Object nurse(ProceedingJoinPoint joinPoint) throws Throwable {
        return cached(joinPoint, "staff:nurse", properties.getStaffTtl(), false);
    }

    @Around("execution(* com.carelink.inpatient.application.port.StaffPort+.listNurses(..))")
    public Object nurses(ProceedingJoinPoint joinPoint) throws Throwable {
        return cached(joinPoint, "staff:nurses", properties.getStaffTtl(), false);
    }

    // ---------- 写时失效 ----------

    @AfterReturning("execution(* com.carelink.inpatient.application.config.DictionaryConfigService.createRoomType(..))"
            + " || execution(* com.carelink.inpatient.application.config.DictionaryConfigService.updateRoomType(..))")
    public void evictRoomTypes() {
        cacheGateway.evictNamespace("dict:room-types");
    }

    @AfterReturning("execution(* com.carelink.inpatient.application.config.DictionaryConfigService.createCareLevel(..))"
            + " || execution(* com.carelink.inpatient.application.config.DictionaryConfigService.updateCareLevel(..))")
    public void evictCareLevels() {
        cacheGateway.evictNamespace("dict:care-levels");
    }

    @AfterReturning("execution(* com.carelink.inpatient.application.config.DictionaryConfigService.createTemplate(..))"
            + " || execution(* com.carelink.inpatient.application.config.DictionaryConfigService.updateTemplate(..))")
    public void evictTemplates() {
        cacheGateway.evictNamespace("dict:templates");
    }

    @AfterReturning("execution(* com.carelink.inpatient.application.config.DictionaryConfigService.createPathway(..))"
            + " || execution(* com.carelink.inpatient.application.config.DictionaryConfigService.updatePathway(..))")
    public void evictPathways() {
        cacheGateway.evictNamespace("dict:pathways");
    }

    @AfterReturning("execution(* com.carelink.inpatient.application.config.WardConfigService.createWard(..))"
            + " || execution(* com.carelink.inpatient.application.config.WardConfigService.updateWard(..))"
            + " || execution(* com.carelink.inpatient.application.config.WardConfigService.saveLayout(..))")
    public void evictWards() {
        cacheGateway.evictNamespace("dict:wards");
    }

    @AfterReturning("execution(* com.carelink.inpatient.application.config.RagConfigService.createRagDoc(..))"
            + " || execution(* com.carelink.inpatient.application.config.RagConfigService.updateRagDoc(..))")
    public void evictRagDocs() {
        cacheGateway.evictNamespace("dict:rag-docs");
        cacheGateway.evictNamespace("rag:corpus-docs");
    }

    @AfterReturning("execution(* com.carelink.inpatient.application.config.RagConfigService.createRagSkill(..))"
            + " || execution(* com.carelink.inpatient.application.config.RagConfigService.updateRagSkill(..))")
    public void evictRagSkills() {
        cacheGateway.evictNamespace("dict:rag-skills");
        cacheGateway.evictNamespace("rag:corpus-skills");
    }

    private Object cached(ProceedingJoinPoint joinPoint, String namespace, Duration ttl,
                          boolean requireStaff) throws Throwable {
        if (requireStaff) {
            // 复刻被缓存方法首行的鉴权，缓存命中不得绕过。
            ActorContext.requireStaff();
        }
        JavaType type = objectMapper.getTypeFactory().constructType(
                ((MethodSignature) joinPoint.getSignature()).getMethod().getGenericReturnType());
        String params = Arrays.deepToString(joinPoint.getArgs());
        return cacheGateway.getOrLoad(namespace, params, type, ttl, () -> {
            try {
                return joinPoint.proceed();
            } catch (Throwable ex) {
                if (ex instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (ex instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException(ex);
            }
        });
    }
}
