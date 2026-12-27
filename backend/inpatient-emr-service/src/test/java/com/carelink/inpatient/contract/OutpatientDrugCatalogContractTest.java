package com.carelink.inpatient.contract;

import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.util.Set;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OutpatientDrugCatalogContractTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtTokenService jwtTokenService;

    private String doctorToken() {
        return jwtTokenService.issueToken(
                new AuthenticatedActor("2001", "王建军", Set.of(RoleCode.DOCTOR), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30));
    }

    @Test
    @DisplayName("门诊处方药品目录搜索接口透传 LI-DRUG-01 并支持按关键词过滤")
    void doctorCanSearchDrugCatalogByKeyword() throws Exception {
        String token = doctorToken();

        mockMvc.perform(get("/api/inpatient/v1/prescriptions/drugs")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(5))
                .andExpect(jsonPath("$.data[0].drugName").value("阿莫西林胶囊"))
                .andExpect(jsonPath("$.data[0].stockQuantity").exists());

        mockMvc.perform(get("/api/inpatient/v1/prescriptions/drugs")
                        .param("keyword", "布洛芬")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].drugId").value("6"))
                .andExpect(jsonPath("$.data[0].drugName").value("布洛芬缓释胶囊"));
    }
}
