# backend/AGENTS.md

> 继承根目录 `../AGENTS.md`，补充 `backend/`（`com.carelink.inpatient`）细粒度规则。

## 1. 常用验证命令（PowerShell）

本机全局 `JAVA_HOME` 默认指向 JDK 17，运行 Maven 前**必须显式指定 JDK 21**：

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot"
cd D:\CareLink\backend
mvn -B test
# 定点单测
mvn -B test -Dtest=IdempotencyContractTest -Dsurefire.failIfNoSpecifiedTests=false
```

## 2. 后端编码硬约束

- **实体时间自动填充**：Flyway 迁移脚本为兼容 H2 已移除 `ON UPDATE CURRENT_TIMESTAMP(3)`，所有实体 `createdAt` 必须标 `@TableField(fill = FieldFill.INSERT)`，`updatedAt` 必须标 `@TableField(fill = FieldFill.INSERT_UPDATE)`，由 `UtcAuditMetaObjectHandler` 统一按 UTC 毫秒填充。
- **主键与序列化**：所有表主键统一 `ASSIGN_ID`（`Long`），`JacksonConfig` 全局将 `Long` 序列化为 JSON 字符串；分页计数 `PageResult.total` 通过 `TotalSerializer` 保持 JSON 数值。
- **严禁触碰主控契约测试**：`src/test/java/com/carelink/inpatient/contract/` 与 `src/test/resources/application-test.yml` 归 OpenCode-主控维护；OpenCode-实现新增单测放 `src/test/java/com/carelink/inpatient/unit/`。
- **跨组适配器**：所有跨组调用必须通过 `infrastructure/integration/port/` 中的 10 个 Port 接口，严格遵守 `COM-01`～`17`、`R026`/`R035`、`PAY-C01`～`03`、`AI-001`/`002` 契约；不得引入 JPA 写模型或硬编码密钥。
