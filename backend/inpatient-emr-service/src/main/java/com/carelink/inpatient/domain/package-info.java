/**
 * 领域层（诚实口径）：本服务是按业务域分包的模块化单体，不是完整 DDD。
 * 聚合、状态机与用例编排在 application 的各业务子包中；domain 只保留
 * 无框架依赖的纯规则（domain.service）与统一异常（domain.exception），
 * 不依赖 application / infrastructure / interfaces，也不依赖 Spring。
 * 该边界由 ArchitectureTest 的 ArchUnit 规则冻结，新增纯规则可放这里，
 * 需要取数或编排的逻辑放 application，不要为凑层数往 domain 塞占位包。
 */
package com.carelink.inpatient.domain;
