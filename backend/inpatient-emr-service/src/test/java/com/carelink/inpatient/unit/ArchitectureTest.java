package com.carelink.inpatient.unit;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.library.freeze.FreezingArchRule;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 架构冻结测试（现状基线，2026-12-27）。
 *
 * <p>定位：按业务域分包的模块化单体，不是完整 DDD。硬规则是当前真实成立的边界，
 * 新增代码不得突破；尚不成立的（application 直连 Mapper/Entity、子包环、
 * infrastructure 反向依赖 interfaces/application 非 Port 类型）用 freeze 存储
 * 或基线计数冻结，只许减少、不许新增。修复一处后应同步下调基线/重新 freeze，
 * 不要为了让测试变绿而放宽规则。
 *
 * <p>依赖：com.tngtech.archunit:archunit:1.3.0（test scope），由协调者统一加入 pom。
 */
class ArchitectureTest {

    private static final String BASE = "com.carelink.inpatient";
    private static JavaClasses classes;

    @BeforeAll
    static void importClasses() {
        classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages(BASE);
        // 防呆：classpath 残缺时宁可直接失败，也不能让 freeze 把基线当作"已修复"清空。
        assertTrue(classes.size() > 300,
                "导入类数异常（" + classes.size() + "），疑似 target/classes 不完整，先完整编译再跑架构测试");
    }

    // ---------- 硬规则：当前成立 ----------

    @Test
    void domainDoesNotDependOnOtherLayers() {
        noClasses().that().resideInAPackage(BASE + ".domain..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        BASE + ".application..", BASE + ".infrastructure..", BASE + ".interfaces..")
                .because("domain 只放纯规则与异常，取数/编排在 application")
                .check(classes);
    }

    @Test
    void domainServiceIsFrameworkFree() {
        // domain.exception.ErrorCode 使用 Spring HttpStatus 为已知例外，不在此规则内；
        // domain.service 纯规则必须零框架依赖。
        noClasses().that().resideInAPackage(BASE + ".domain.service..")
                .should().dependOnClassesThat().resideInAPackage("org.springframework..")
                .check(classes);
        noClasses().that().resideInAPackage(BASE + ".domain..")
                .should().beAnnotatedWith("org.springframework.stereotype.Component")
                .orShould().beAnnotatedWith("org.springframework.stereotype.Service")
                .check(classes);
    }

    @Test
    void applicationDoesNotDependOnInterfaces() {
        noClasses().that().resideInAPackage(BASE + ".application..")
                .should().dependOnClassesThat().resideInAPackage(BASE + ".interfaces..")
                .because("PageResult 已移至 application.common，application 不得反向依赖 REST 层")
                .check(classes);
    }

    @Test
    void controllersDoNotTouchPersistenceOrPorts() {
        noClasses().that().resideInAPackage(BASE + ".interfaces..")
                .and().haveSimpleNameEndingWith("Controller")
                .should().dependOnClassesThat().resideInAnyPackage(
                        BASE + ".infrastructure.persistence..", BASE + ".application.port..")
                .because("Controller 只做鉴权/校验/DTO 转换，经 application 服务访问数据与跨组 Port")
                .check(classes);
        noClasses().that().resideInAPackage(BASE + ".interfaces..")
                .should().dependOnClassesThat().resideInAPackage(BASE + ".infrastructure.persistence..")
                .check(classes);
    }

    @Test
    void portsLiveInApplicationPort() {
        // Port 接口由 application 定义、infrastructure 适配器实现；旧位置不得复活。
        classes().that().resideInAPackage(BASE + ".application.port")
                .and().haveSimpleNameEndingWith("Port")
                .should().beInterfaces()
                .check(classes);
        noClasses().should().resideInAPackage(BASE + ".infrastructure.integration.port..")
                .check(classes);
    }

    // ---------- 冻结规则：现状不成立，只许减少 ----------

    /**
     * application 子包环现状普遍存在（ai/emr/order/nursing 等互相引用），
     * slices freeze 存储会枚举数千条环路径，改用基线计数棘轮：
     * 统计落在强连通分量内的子包间依赖边数，只许减少、不许新增环边。
     */
    @Test
    void applicationSubpackageCycleBaseline() {
        String prefix = BASE + ".application.";
        java.util.Map<String, java.util.Set<String>> graph = new java.util.HashMap<>();
        classes.stream()
                .filter(c -> c.getPackageName().startsWith(prefix))
                .forEach(c -> {
                    String from = subpackage(prefix, c.getPackageName());
                    c.getDirectDependenciesFromSelf().forEach(d -> {
                        String targetPkg = d.getTargetClass().getPackageName();
                        if (targetPkg.startsWith(prefix)) {
                            String to = subpackage(prefix, targetPkg);
                            if (!from.equals(to)) {
                                graph.computeIfAbsent(from, k -> new java.util.HashSet<>()).add(to);
                            }
                        }
                    });
                });
        long cyclicEdges = graph.entrySet().stream()
                .flatMap(e -> e.getValue().stream().map(to -> new String[]{e.getKey(), to}))
                .filter(edge -> reaches(graph, edge[1], edge[0]))
                .count();
        System.out.println("[arch] application cyclic subpackage edges = " + cyclicEdges);
        int baseline = 58; // 实测 55（2026-12-27），合并后下调至实测值
        assertTrue(cyclicEdges <= baseline,
                "application 子包环边数 " + cyclicEdges + " 超过冻结基线 " + baseline);
    }

    private static String subpackage(String prefix, String packageName) {
        String rest = packageName.substring(prefix.length());
        int dot = rest.indexOf('.');
        return dot < 0 ? rest : rest.substring(0, dot);
    }

    private static boolean reaches(java.util.Map<String, java.util.Set<String>> graph,
                                   String start, String goal) {
        java.util.Deque<String> stack = new java.util.ArrayDeque<>(java.util.List.of(start));
        java.util.Set<String> seen = new java.util.HashSet<>();
        while (!stack.isEmpty()) {
            String node = stack.pop();
            if (node.equals(goal)) {
                return true;
            }
            if (seen.add(node)) {
                stack.addAll(graph.getOrDefault(node, java.util.Set.of()));
            }
        }
        return false;
    }

    @Test
    void infrastructureDoesNotDependOnInterfacesFrozen() {
        // 现状：SecurityConfig 与各 Filter 借用 interfaces.rest.ApiResponse 写错误响应。
        ArchRule rule = noClasses().that().resideInAPackage(BASE + ".infrastructure..")
                .should().dependOnClassesThat().resideInAPackage(BASE + ".interfaces..");
        FreezingArchRule.freeze(rule).check(classes);
    }

    @Test
    void infrastructureDoesNotDependOnApplicationExceptPortsFrozen() {
        // 现状：演示种子借用 application.common.ConfigJson，
        // PatientPort 适配器借用 application.allergy.LocalAllergyLookup。
        // 依赖 application.port 是正确方向，不在此列。
        ArchRule rule = noClasses().that().resideInAPackage(BASE + ".infrastructure..")
                .should().dependOnClassesThat(
                        JavaClass.Predicates.resideInAPackage(BASE + ".application..")
                                .and(JavaClass.Predicates.resideOutsideOfPackage(BASE + ".application.port..")));
        FreezingArchRule.freeze(rule).check(classes);
    }

    /**
     * application 直连 MyBatis Mapper/Entity 是当前最大架构债（模块化单体的既成事实），
     * 逐边 freeze 存储过重，改用基线计数棘轮：依赖 persistence 的 application 类
     * 只许减少。新增直连前先想想能否走已有服务/Port；确需新增时同步上调基线并说明。
     * 基线含少量余量以容纳并行分支合并，合并后应按实测下调。
     */
    /**
     * P2 四热点 Mapper 已建 Repository 门面（application.port 的 WardRepository /
     * InpatientEncounterRepository / BedRepository / EmrRecordRepository，
     * 实现在 infrastructure.persistence.repository）：application 不得再直连
     * 这四个 Mapper，硬规则锁定防回退；其余 Mapper 直连走下方计数棘轮。
     */
    @Test
    void applicationDoesNotDirectlyUseHotspotMappers() {
        noClasses().that().resideInAPackage(BASE + ".application..")
                .should().dependOnClassesThat(JavaClass.Predicates.belongToAnyOf(
                        com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper.class,
                        com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper.class,
                        com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper.class,
                        com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper.class))
                .because("四热点 Mapper 经 application.port 的 Repository 门面访问")
                .check(classes);
    }

    /**
     * application 直连 MyBatis Mapper 的类数棘轮（P2）：四热点门面化后实测下调，
     * 只许减少。新增直连前先考虑走已有服务/Repository 门面；确需新增时同步
     * 上调基线并说明。
     */
    @Test
    void applicationDirectMapperDependencyBaseline() {
        long count = classes.stream()
                .filter(c -> c.getPackageName().startsWith(BASE + ".application"))
                .filter(c -> c.getDirectDependenciesFromSelf().stream()
                        .anyMatch(d -> d.getTargetClass().getPackageName()
                                .startsWith(BASE + ".infrastructure.persistence.mapper")))
                .count();
        System.out.println("[arch] application->mapper classes = " + count);
        int baseline = 74; // 实测 74（2026-12-27，四热点门面化后；并行分支合并后复测下调）
        assertTrue(count <= baseline,
                "application 直连 Mapper 的类数 " + count + " 超过冻结基线 " + baseline);
    }

    @Test
    void applicationPersistenceDependencyBaseline() {
        long count = classes.stream()
                .filter(c -> c.getPackageName().startsWith(BASE + ".application"))
                .filter(c -> c.getDirectDependenciesFromSelf().stream()
                        .anyMatch(d -> d.getTargetClass().getPackageName()
                                .startsWith(BASE + ".infrastructure.persistence")))
                .count();
        System.out.println("[arch] application->persistence classes = " + count);
        int baseline = 116; // 实测 116（2026-12-27 并行拆分合并后；四热点门面化不减 Entity 依赖，此计数随拆分增类）
        assertTrue(count <= baseline,
                "application 直连 persistence 的类数 " + count + " 超过冻结基线 " + baseline);
    }
}
