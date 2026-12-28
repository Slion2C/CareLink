package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.port.LiDrugPort;
import com.carelink.inpatient.infrastructure.integration.joint.JointLiDrugAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.LiInternalFeignClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Feign;
import feign.Request;
import feign.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.http.HttpMessageConverters;
import org.springframework.cloud.openfeign.support.SpringDecoder;
import org.springframework.cloud.openfeign.support.SpringEncoder;
import org.springframework.cloud.openfeign.support.SpringMvcContract;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 李组真实响应形状契约（2026-12-28 从沈组服务器直测李组 18083 实测）：
 * LI-DRUG-01 返回 data:{items:[...]}；LI-DRUG-04 只认 {drugIds:[...]} 请求，
 * 响应 interactions/uncheckedPairs。沈组侧吸收，李组零改动。
 */
class LiRealShapeContractTest {

    private JointLiDrugAdapter adapter(Function<Request, String> bodyFn,
                                       AtomicReference<Request> captured) {
        ObjectMapper mapper = new ObjectMapper();
        HttpMessageConverters converters =
                new HttpMessageConverters(new MappingJackson2HttpMessageConverter(mapper));
        LiInternalFeignClient li = Feign.builder()
                .contract(new SpringMvcContract())
                .encoder(new SpringEncoder(() -> converters))
                .decoder(new SpringDecoder(() -> converters))
                .client((request, options) -> {
                    captured.set(request);
                    return Response.builder()
                            .status(200).reason("OK").request(request)
                            .headers(Map.of("Content-Type", List.of("application/json")))
                            .body(bodyFn.apply(request), StandardCharsets.UTF_8)
                            .build();
                })
                .target(LiInternalFeignClient.class, "http://li.internal");
        return new JointLiDrugAdapter(li);
    }

    private static String envelope(String data) {
        return "{\"code\":200,\"message\":\"操作成功\",\"data\":" + data
                + ",\"traceId\":\"t\",\"timestamp\":\"2026-12-28T00:00:00Z\"}";
    }

    @Test
    @DisplayName("LI-DRUG-01 李组真实形状 data:{items:[...]} 可解析，无 enabled 按启用")
    void drugListItemsShape() {
        AtomicReference<Request> captured = new AtomicReference<>();
        JointLiDrugAdapter adapter = adapter(req -> envelope(
                "{\"items\":["
                        + "{\"drugId\":1,\"drugName\":\"头孢克肟\",\"stockQuantity\":50},"
                        + "{\"drugId\":7,\"drugName\":\"布洛芬\",\"stockQuantity\":80},"
                        + "{\"drugId\":5,\"drugName\":\"阿莫西林\",\"stockQuantity\":100}]}"),
                captured);
        List<LiDrugPort.LiDrugItem> drugs = adapter.listDrugs(null);
        assertThat(drugs).hasSize(3);
        assertThat(drugs.get(2).drugName()).isEqualTo("阿莫西林");
        assertThat(drugs.get(2).drugId()).isEqualTo("5");
        // 已映射条目（李组7布洛芬→沈组6、李组5阿莫西林→沈组5）无 enabled 按启用；
        // 未映射的李组独有条目标记不可开（主数据映射，防串药）
        assertThat(drugs.get(1).drugId()).isEqualTo("6");
        assertThat(drugs.get(1).isEnabled()).isTrue();
        assertThat(drugs.get(2).isEnabled()).isTrue();
        assertThat(drugs.get(0).isEnabled()).isFalse();
    }

    @Test
    @DisplayName("LI-DRUG-01 旧形状 data:[...] 仍兼容")
    void drugListArrayShapeStillWorks() {
        AtomicReference<Request> captured = new AtomicReference<>();
        JointLiDrugAdapter adapter = adapter(req -> envelope(
                "[{\"drugId\":\"5\",\"drugName\":\"阿莫西林胶囊\",\"enabled\":true}]"), captured);
        assertThat(adapter.listDrugs("阿莫西林")).hasSize(1);
    }

    @Test
    @DisplayName("LI-DRUG-04 请求只发 {drugIds:[...]}，interactions MILD 映射为警告不阻断")
    void interactionRequestAndMildMapping() {
        AtomicReference<Request> captured = new AtomicReference<>();
        JointLiDrugAdapter adapter = adapter(req -> envelope(
                "{\"interactions\":[{\"drugId\":5,\"relatedDrugId\":7,"
                        + "\"severity\":\"MILD\",\"message\":\"阿莫西林与布洛芬轻微相互作用\"}],"
                        + "\"uncheckedPairs\":[]}"), captured);
        LiDrugPort.InteractionCheckResult result = adapter.checkInteractions(List.of(
                new LiDrugPort.InteractionCheckItem("5", "阿莫西林"),
                new LiDrugPort.InteractionCheckItem("6", "布洛芬"),
                new LiDrugPort.InteractionCheckItem("5", "阿莫西林")));
        String body = new String(captured.get().body(), StandardCharsets.UTF_8);
        // 出站按李组目录 ID：阿莫西林 5、布洛芬沈组6→李组7
        assertThat(body).isEqualTo("{\"drugIds\":[\"5\",\"7\"]}");
        assertThat(result.isBlocked()).isFalse();
        assertThat(result.isUnchecked()).isFalse();
        assertThat(result.warnings()).hasSize(1);
        assertThat(result.warnings().get(0).severity()).isEqualTo("MILD");
        // 警告 ID 反查回沈组口径
        assertThat(result.warnings().get(0).drugId()).isEqualTo("5");
        assertThat(result.warnings().get(0).relatedDrugId()).isEqualTo("6");
    }

    @Test
    @DisplayName("LI-DRUG-04 uncheckedPairs 非空即 unchecked=true，未知组合不冒充安全")
    void uncheckedPairsMeansUnchecked() {
        AtomicReference<Request> captured = new AtomicReference<>();
        JointLiDrugAdapter adapter = adapter(req -> envelope(
                "{\"interactions\":[],\"uncheckedPairs\":[{\"drugId\":5,\"relatedDrugId\":7}],"
                        + "\"unchecked\":false}"), captured);
        LiDrugPort.InteractionCheckResult result = adapter.checkInteractions(List.of(
                new LiDrugPort.InteractionCheckItem("5", "阿莫西林"),
                new LiDrugPort.InteractionCheckItem("6", "布洛芬")));
        assertThat(result.isUnchecked()).isTrue();
        assertThat(result.isBlocked()).isFalse();
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    @DisplayName("LI-DRUG-04 interactions HIGH 推导阻断；旧 warnings/blocked 形状仍兼容")
    void interactionHighBlocksAndLegacyShape() {
        AtomicReference<Request> captured = new AtomicReference<>();
        JointLiDrugAdapter high = adapter(req -> envelope(
                "{\"interactions\":[{\"drugId\":5,\"relatedDrugId\":7,"
                        + "\"severity\":\"HIGH\",\"message\":\"禁止联用\"}],\"uncheckedPairs\":[]}"),
                captured);
        LiDrugPort.InteractionCheckResult blocked = high.checkInteractions(List.of(
                new LiDrugPort.InteractionCheckItem("5", "阿莫西林"),
                new LiDrugPort.InteractionCheckItem("6", "布洛芬")));
        assertThat(blocked.isBlocked()).isTrue();
        assertThat(blocked.isUnchecked()).isFalse();

        JointLiDrugAdapter legacy = adapter(req -> envelope(
                "{\"unchecked\":false,\"blocked\":true,\"warnings\":[{\"drugId\":\"5\","
                        + "\"relatedDrugId\":\"7\",\"severity\":\"HIGH\",\"message\":\"出血风险\"}]}"),
                captured);
        LiDrugPort.InteractionCheckResult legacyResult = legacy.checkInteractions(List.of(
                new LiDrugPort.InteractionCheckItem("5", "阿莫西林"),
                new LiDrugPort.InteractionCheckItem("6", "布洛芬")));
        assertThat(legacyResult.isBlocked()).isTrue();
        assertThat(legacyResult.warnings()).hasSize(1);
    }
}
