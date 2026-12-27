/**
 * 出站 Port 接口：application 定义、infrastructure 的 joint/stub 适配器实现，
 * 依赖方向 infrastructure -&gt; application.port。IdempotencyKeys 为跨组写接口
 * 幂等键的派生/校验工具，与 Port 同置于此。
 */
package com.carelink.inpatient.application.port;
