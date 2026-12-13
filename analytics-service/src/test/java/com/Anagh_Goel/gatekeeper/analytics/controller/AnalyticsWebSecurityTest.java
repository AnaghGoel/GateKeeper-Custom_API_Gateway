package com.Anagh_Goel.gatekeeper.analytics.controller;

import com.Anagh_Goel.gatekeeper.analytics.config.SecurityConfig;
import com.Anagh_Goel.gatekeeper.analytics.dto.responseDto.AnalyticsSummaryResponse;
import com.Anagh_Goel.gatekeeper.analytics.dto.responseDto.PagedAccessEventsResponse;
import com.Anagh_Goel.gatekeeper.analytics.dto.responseDto.RouteAnalyticsResponse;
import com.Anagh_Goel.gatekeeper.analytics.exception.GlobalExceptionHandler;
import com.Anagh_Goel.gatekeeper.analytics.service.AnalyticsService;
import com.Anagh_Goel.gatekeeper.analytics.service.TenantContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.web.servlet.MockMvc;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {
        HealthController.class,
        TenantAnalyticsController.class,
        PlatformAnalyticsController.class
})
@Import({
        SecurityConfig.class,
        TenantContext.class,
        GlobalExceptionHandler.class,
        AnalyticsWebSecurityTest.TestBeans.class
})
class AnalyticsWebSecurityTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private StubAnalyticsService analyticsService;

    @Value("${security.jwt.secret}")
    private String jwtSecret;

    private JwtEncoder jwtEncoder;

    @BeforeEach
    void setUp() {
        SecretKey secretKey = new SecretKeySpec(jwtSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        jwtEncoder = NimbusJwtEncoder.withSecretKey(secretKey).algorithm(MacAlgorithm.HS256).build();
        analyticsService.lastOrganizationId = null;
    }

    @Test
    void healthEndpointIsPublic() throws Exception {
        mockMvc.perform(get("/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.appStatus").value("UP"));
    }

    @Test
    void tenantSummaryRequiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/analytics/tenant/summary"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void tenantEndpointsEnforceTenantAdminRoleAndOrgClaim() throws Exception {
        String platformToken = issueToken("platform-admin", "PLATFORM_ADMIN", null);
        mockMvc.perform(get("/api/analytics/tenant/summary")
                        .header("Authorization", "Bearer " + platformToken))
                .andExpect(status().isForbidden());

        String missingOrgToken = issueToken("broken-tenant", "TENANT_ADMIN", null);
        mockMvc.perform(get("/api/analytics/tenant/summary")
                        .header("Authorization", "Bearer " + missingOrgToken))
                .andExpect(status().isForbidden());

        String tenantToken = issueToken("foodfast-admin", "TENANT_ADMIN", 12L);
        mockMvc.perform(get("/api/analytics/tenant/summary")
                        .header("Authorization", "Bearer " + tenantToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.organizationId").value(12))
                .andExpect(jsonPath("$.totalRequests").value(5));
        assertEquals(12L, analyticsService.lastOrganizationId);
    }

    @Test
    void platformEndpointsRequirePlatformAdminRole() throws Exception {
        String tenantToken = issueToken("foodfast-admin", "TENANT_ADMIN", 12L);
        mockMvc.perform(get("/api/analytics/platform/summary")
                        .header("Authorization", "Bearer " + tenantToken))
                .andExpect(status().isForbidden());

        String platformToken = issueToken("platform-admin", "PLATFORM_ADMIN", null);
        mockMvc.perform(get("/api/analytics/platform/summary")
                        .param("organizationId", "99")
                        .header("Authorization", "Bearer " + platformToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.organizationId").value(99));
        assertEquals(99L, analyticsService.lastOrganizationId);
    }

    @Test
    void invalidIsoTimestampReturnsBadRequest() throws Exception {
        String tenantToken = issueToken("foodfast-admin", "TENANT_ADMIN", 12L);
        mockMvc.perform(get("/api/analytics/tenant/events")
                        .param("from", "not-a-timestamp")
                        .header("Authorization", "Bearer " + tenantToken))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void corsAllowsControlPlaneOrigin() throws Exception {
        mockMvc.perform(options("/api/analytics/tenant/summary")
                        .header("Origin", "http://localhost:8081")
                        .header("Access-Control-Request-Method", "GET")
                        .header("Access-Control-Request-Headers", "Authorization"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:8081"));
    }

    private String issueToken(String subject, String role, Long organizationId) {
        Instant now = Instant.now();
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
                .issuer("gatekeeper-api-management")
                .issuedAt(now)
                .expiresAt(now.plusSeconds(300))
                .subject(subject)
                .claim("role", role);
        if (organizationId != null) {
            claims.claim("organizationId", organizationId);
        }
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        return jwtEncoder.encode(JwtEncoderParameters.from(header, claims.build())).getTokenValue();
    }

    @TestConfiguration
    static class TestBeans {
        @Bean
        @Primary
        StubAnalyticsService stubAnalyticsService() {
            return new StubAnalyticsService();
        }
    }

    static class StubAnalyticsService extends AnalyticsService {
        Long lastOrganizationId;

        StubAnalyticsService() {
            super(null);
        }

        @Override
        public AnalyticsSummaryResponse getSummary(Long organizationId, String routeId,
                                                   LocalDateTime from, LocalDateTime to) {
            this.lastOrganizationId = organizationId;
            return new AnalyticsSummaryResponse(
                    organizationId, from, to, 5, 4, 1, 0, 0, 0, 12.5, 30, Map.of("SUCCESS", 4L));
        }

        @Override
        public List<RouteAnalyticsResponse> getRouteBreakdown(Long organizationId,
                                                              LocalDateTime from, LocalDateTime to) {
            this.lastOrganizationId = organizationId;
            return List.of();
        }

        @Override
        public PagedAccessEventsResponse getEvents(Long organizationId, String routeId, String outcome,
                                                   Integer statusCode, LocalDateTime from, LocalDateTime to,
                                                   int page, int size) {
            this.lastOrganizationId = organizationId;
            return new PagedAccessEventsResponse(List.of(), page, size, 0, 0);
        }
    }
}
