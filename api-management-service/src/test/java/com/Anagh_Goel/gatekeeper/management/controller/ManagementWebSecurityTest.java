package com.Anagh_Goel.gatekeeper.management.controller;

import com.Anagh_Goel.gatekeeper.management.config.SecurityConfig;
import com.Anagh_Goel.gatekeeper.management.dto.requestDto.LoginRequest;
import com.Anagh_Goel.gatekeeper.management.dto.requestDto.RouteRequest;
import com.Anagh_Goel.gatekeeper.management.dto.responseDto.LoginResponse;
import com.Anagh_Goel.gatekeeper.management.dto.responseDto.OrganizationResponse;
import com.Anagh_Goel.gatekeeper.management.dto.responseDto.RouteResponse;
import com.Anagh_Goel.gatekeeper.management.exception.GlobalExceptionHandler;
import com.Anagh_Goel.gatekeeper.management.service.AuthenticationService;
import com.Anagh_Goel.gatekeeper.management.service.OrganizationService;
import com.Anagh_Goel.gatekeeper.management.service.RouteService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {
        AuthenticationController.class,
        PlatformOrganizationController.class,
        TenantRouteController.class,
        GatewayConfigurationController.class
})
@Import({
        SecurityConfig.class,
        GlobalExceptionHandler.class,
        ManagementWebSecurityTest.TestBeans.class
})
class ManagementWebSecurityTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtEncoder jwtEncoder;

    @Test
    void loginEndpointIsPublic() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"platform-admin\",\"password\":\"platform123\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("PLATFORM_ADMIN"));
    }

    @Test
    void platformRoutesRequirePlatformAdminRole() throws Exception {
        mockMvc.perform(get("/api/platform/organizations"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/platform/organizations")
                        .header("Authorization", "Bearer " + issueToken("foodfast-admin", "TENANT_ADMIN", 1L)))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/platform/organizations")
                        .header("Authorization", "Bearer " + issueToken("platform-admin", "PLATFORM_ADMIN", null)))
                .andExpect(status().isOk());
    }

    @Test
    void tenantAndGatewayRoutesEnforceRoleIsolation() throws Exception {
        String platformToken = issueToken("platform-admin", "PLATFORM_ADMIN", null);
        String tenantToken = issueToken("foodfast-admin", "TENANT_ADMIN", 1L);
        String gatewayToken = issueToken("gateway-service", "GATEWAY_SERVICE", null);

        mockMvc.perform(get("/api/tenant/routes")
                        .header("Authorization", "Bearer " + platformToken))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/tenant/routes")
                        .header("Authorization", "Bearer " + tenantToken))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/gateway/routes")
                        .header("Authorization", "Bearer " + tenantToken))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/gateway/routes")
                        .header("Authorization", "Bearer " + gatewayToken))
                .andExpect(status().isOk());
    }

    @Test
    void invalidRoutePayloadReturnsStructuredValidationErrors() throws Exception {
        String tenantToken = issueToken("foodfast-admin", "TENANT_ADMIN", 1L);

        mockMvc.perform(post("/api/tenant/routes")
                        .header("Authorization", "Bearer " + tenantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.errors.routeId").exists());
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
        AuthenticationService stubAuthenticationService() {
            return new AuthenticationService(null, null, null, 3600) {
                @Override
                public LoginResponse login(LoginRequest request) {
                    return new LoginResponse("demo-token", "Bearer", 3600L, "PLATFORM_ADMIN", null);
                }
            };
        }

        @Bean
        @Primary
        OrganizationService stubOrganizationService() {
            return new OrganizationService(null, null, null, null, null, null, null) {
                @Override
                public List<OrganizationResponse> findAll() {
                    return List.of();
                }
            };
        }

        @Bean
        @Primary
        RouteService stubRouteService() {
            return new RouteService(null, null, null, null, null, null, null) {
                @Override
                public List<RouteResponse> findAllForTenant() {
                    return List.of();
                }

                @Override
                public List<RouteResponse> findAllActiveForGateway() {
                    return List.of();
                }

                @Override
                public RouteResponse create(RouteRequest request) {
                    return null;
                }
            };
        }
    }
}
