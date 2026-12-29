package com.carelink.inpatient.unit;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 部署装配完整性：joint 联调必填变量（与 StartupSecretValidator 口径一致）
 * 必须同时出现在 deploy/docker-compose.yml（透传给后端容器）与
 * deploy/.env.example（运维填写入口），且 application.yml 实际读取的
 * 服务令牌变量名与之对齐，避免配了 .env 却进不了容器。
 */
class JointDeployAssemblyTest {

    /** joint 必填：模式、内部密钥、余组令牌、五组 Base URL（启动护栏强制）。 */
    private static final List<String> JOINT_REQUIRED = List.of(
            "CARELINK_INTEGRATION_MODE",
            "CARELINK_INTERNAL_SERVICE_SECRET",
            "CARELINK_YU_SERVICE_TOKEN",
            "CARELINK_COMMON_BASE_URL",
            "CARELINK_REGISTRATION_BASE_URL",
            "CARELINK_PAY_BASE_URL",
            "CARELINK_AI_BASE_URL",
            "CARELINK_LI_BASE_URL");

    /** 第二阶段服务令牌 + 按调用方拆分的入站令牌 + 合成身份开关（application.yml 实际变量名）。 */
    private static final List<String> SERVICE_TOKEN_VARS = List.of(
            "CARELINK_YU_SERVICE_TOKEN",
            "CARELINK_LI_SERVICE_TOKEN",
            "CARELINK_LI_EXAM_TOKEN",
            "CARELINK_LI_GRANT_PRIVATE_KEY",
            "CARELINK_LI_GRANT_KID",
            "CARELINK_YU_INBOUND_TOKEN",
            "CARELINK_LI_INBOUND_TOKEN",
            "CARELINK_LI_EMR_READ_ENABLED",
            "CARELINK_YU_AUTH_BASE_URL",
            "CARELINK_INBOUND_SERVICE_TOKEN",
            "CARELINK_INTERNAL_ACCEPT_SERVICE_TOKEN",
            "CARELINK_INTERNAL_SERVICE_TOKEN_ACTOR_ENABLED",
            "CARELINK_INTERNAL_SERVICE_TOKEN_ACTOR_NOT_REQUIRED");

    /** 本地真实模型与雪花节点标识（application.yml 实际变量名，compose 须透传）。 */
    private static final List<String> DEPLOY_PASSTHROUGH_VARS = List.of(
            "CARELINK_LOCAL_AI_ENABLED",
            "CARELINK_LOCAL_AI_BASE_URL",
            "CARELINK_LOCAL_AI_API_KEY",
            "CARELINK_LOCAL_AI_MODEL",
            "CARELINK_LOCAL_AI_TIMEOUT_MS",
            "CARELINK_LOCAL_AI_TEMPERATURE",
            "CARELINK_SNOWFLAKE_WORKER_ID",
            "CARELINK_SNOWFLAKE_DATACENTER_ID");

    @Test
    void composeAndEnvExampleContainAllJointRequiredVars() throws IOException {
        Path root = repoRoot();
        String compose = Files.readString(
                root.resolve("deploy/docker-compose.yml"), StandardCharsets.UTF_8);
        String envExample = Files.readString(
                root.resolve("deploy/.env.example"), StandardCharsets.UTF_8);
        String validateScript = Files.readString(
                root.resolve("deploy/scripts/validate-deploy.ps1"), StandardCharsets.UTF_8);

        for (String key : JOINT_REQUIRED) {
            assertThat(compose).as("compose 透传 %s", key).contains("${" + key);
            assertThat(envExample).as(".env.example 定义 %s", key)
                    .containsPattern("(?m)^#?\\s*" + key + "=");
        }
        for (String key : SERVICE_TOKEN_VARS) {
            assertThat(compose).as("compose 透传 %s", key).contains("${" + key);
            assertThat(envExample).as(".env.example 定义 %s", key)
                    .containsPattern("(?m)^" + key + "=");
            assertThat(validateScript).as("校验脚本覆盖 %s", key).contains(key);
        }
        for (String key : DEPLOY_PASSTHROUGH_VARS) {
            assertThat(compose).as("compose 透传 %s", key).contains("${" + key);
            assertThat(envExample).as(".env.example 定义 %s", key)
                    .containsPattern("(?m)^" + key + "=");
            assertThat(validateScript).as("校验脚本覆盖 %s", key).contains(key);
        }
        // backend/.env.example 须含李组 Base URL 与按调用方拆分的入站令牌
        String backendEnvExample = Files.readString(
                root.resolve("backend/.env.example"), StandardCharsets.UTF_8);
        for (String key : List.of("CARELINK_LI_BASE_URL",
                "CARELINK_YU_INBOUND_TOKEN", "CARELINK_LI_INBOUND_TOKEN",
                "CARELINK_LI_EMR_READ_ENABLED",
                "CARELINK_INTERNAL_SERVICE_TOKEN_ACTOR_NOT_REQUIRED")) {
            assertThat(backendEnvExample).as("backend/.env.example 定义 %s", key)
                    .containsPattern("(?m)^" + key + "=");
        }
    }

    @Test
    void applicationYmlReadsSameServiceTokenVarNames() throws IOException {
        Path root = repoRoot();
        String applicationYml = Files.readString(root.resolve(
                "backend/inpatient-emr-service/src/main/resources/application.yml"),
                StandardCharsets.UTF_8);
        for (String key : SERVICE_TOKEN_VARS) {
            assertThat(applicationYml).as("application.yml 读取 %s", key)
                    .contains("${" + key + ":");
        }
        for (String key : DEPLOY_PASSTHROUGH_VARS) {
            assertThat(applicationYml).as("application.yml 读取 %s", key)
                    .contains("${" + key + ":");
        }
        // 合成身份开关默认关、显式声明不用默认关、接受服务令牌默认开（与既有语义一致）
        assertThat(applicationYml)
                .contains("${CARELINK_INTERNAL_SERVICE_TOKEN_ACTOR_ENABLED:false}");
        assertThat(applicationYml)
                .contains("${CARELINK_INTERNAL_SERVICE_TOKEN_ACTOR_NOT_REQUIRED:false}");
        assertThat(applicationYml)
                .contains("${CARELINK_INTERNAL_ACCEPT_SERVICE_TOKEN:true}");
    }

    /** surefire 工作目录为模块目录，向上定位含 deploy/docker-compose.yml 的仓库根。 */
    private static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null) {
            if (Files.isRegularFile(dir.resolve("deploy/docker-compose.yml"))
                    && Files.isRegularFile(dir.resolve(
                            "backend/inpatient-emr-service/src/main/resources/application.yml"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("未定位到仓库根（deploy/docker-compose.yml）");
    }
}
