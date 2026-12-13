package com.Anagh_Goel.gatekeeper.management.service;

import com.Anagh_Goel.gatekeeper.management.dto.requestDto.HeaderRuleRequest;
import com.Anagh_Goel.gatekeeper.management.dto.requestDto.RouteRequest;
import com.Anagh_Goel.gatekeeper.management.dto.requestDto.RouteStatusRequest;
import com.Anagh_Goel.gatekeeper.management.dto.responseDto.RouteResponse;
import com.Anagh_Goel.gatekeeper.management.entity.ApiRoute;
import com.Anagh_Goel.gatekeeper.management.entity.Organization;
import com.Anagh_Goel.gatekeeper.management.entity.OrganizationStatus;
import com.Anagh_Goel.gatekeeper.management.entity.RouteConfigurationVersion;
import com.Anagh_Goel.gatekeeper.management.event.GatewayConfigurationEventService;
import com.Anagh_Goel.gatekeeper.management.exception.ApiException;
import com.Anagh_Goel.gatekeeper.management.repository.ApiRouteRepository;
import com.Anagh_Goel.gatekeeper.management.repository.ControlPlaneAuditRecordRepository;
import com.Anagh_Goel.gatekeeper.management.repository.RouteConfigurationVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class RouteServiceTest {

    private Organization org;
    private Map<Long, ApiRoute> routeStore;
    private List<RouteConfigurationVersion> versions;
    private List<String> auditActions;
    private List<String> publishedEvents;
    private RouteService routeService;

    @BeforeEach
    void setUp() {
        org = new Organization();
        org.setId(10L);
        org.setName("FoodFast");
        org.setSlug("foodfast");
        org.setStatus(OrganizationStatus.ACTIVE);

        routeStore = new LinkedHashMap<>();
        versions = new ArrayList<>();
        auditActions = new ArrayList<>();
        publishedEvents = new ArrayList<>();
        AtomicLong seq = new AtomicLong(1);

        ApiRouteRepository apiRouteRepository = (ApiRouteRepository) Proxy.newProxyInstance(
                ApiRouteRepository.class.getClassLoader(),
                new Class<?>[]{ApiRouteRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "existsByOrganizationIdAndRouteId" -> routeStore.values().stream()
                            .anyMatch(r -> r.getOrganization().getId().equals(args[0])
                                    && r.getRouteId().equals(args[1]));
                    case "save" -> {
                        ApiRoute route = (ApiRoute) args[0];
                        if (route.getId() == null) {
                            route.setId(seq.getAndIncrement());
                        }
                        routeStore.put(route.getId(), route);
                        yield route;
                    }
                    case "findByIdAndOrganizationId" -> Optional.ofNullable(routeStore.get(args[0]))
                            .filter(r -> r.getOrganization().getId().equals(args[1]));
                    case "findAllByOrganizationId" -> routeStore.values().stream()
                            .filter(r -> r.getOrganization().getId().equals(args[0]))
                            .toList();
                    case "delete" -> {
                        ApiRoute route = (ApiRoute) args[0];
                        routeStore.remove(route.getId());
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });

        RouteConfigurationVersionRepository versionRepository = (RouteConfigurationVersionRepository) Proxy.newProxyInstance(
                RouteConfigurationVersionRepository.class.getClassLoader(),
                new Class<?>[]{RouteConfigurationVersionRepository.class},
                (proxy, method, args) -> {
                    if ("save".equals(method.getName())) {
                        RouteConfigurationVersion v = (RouteConfigurationVersion) args[0];
                        versions.add(v);
                        return v;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });

        ControlPlaneAuditRecordRepository auditRepo = (ControlPlaneAuditRecordRepository) Proxy.newProxyInstance(
                ControlPlaneAuditRecordRepository.class.getClassLoader(),
                new Class<?>[]{ControlPlaneAuditRecordRepository.class},
                (proxy, method, args) -> List.of());

        TenantContext tenantContext = new TenantContext(null) {
            @Override
            public Organization getOrganization() {
                return org;
            }
        };

        AuditService auditService = new AuditService(null) {
            @Override
            public void record(Organization organization, String action, String resourceType,
                               String resourceId, long startedAt, String details) {
                auditActions.add(action + ":" + resourceId);
            }
        };

        GatewayConfigurationEventService eventService = new GatewayConfigurationEventService(null) {
            @Override
            public void publish(String changeType, Long organizationId, String routeId, Long configurationVersion) {
                publishedEvents.add(changeType + ":" + organizationId + ":" + routeId + ":v" + configurationVersion);
            }
        };

        routeService = new RouteService(
                apiRouteRepository, versionRepository, auditRepo,
                tenantContext, auditService, new ObjectMapper(), eventService);
    }

    @Test
    void createPersistsVersionAuditAndKafkaEvent() {
        RouteResponse created = routeService.create(validRequest("orders", "/foodfast/orders/**"));

        assertEquals("orders", created.getRouteId());
        assertEquals(1L, created.getConfigurationVersion());
        assertEquals(Set.of("GET", "POST"), created.getAllowedMethods());
        assertEquals(1, versions.size());
        assertEquals("CREATED", versions.get(0).getChangeType());
        assertEquals(List.of("CREATE_ROUTE:orders"), auditActions);
        assertEquals(List.of("CREATED:10:orders:v1"), publishedEvents);
    }

    @Test
    void createRejectsWrongTenantPrefixOrInvalidUrlOrDuplicateRouteId() {
        ApiException badPrefix = assertThrows(ApiException.class,
                () -> routeService.create(validRequest("orders", "/other-tenant/orders/**")));
        assertEquals(HttpStatus.BAD_REQUEST, badPrefix.getStatus());

        RouteRequest badUrlReq = validRequest("orders", "/foodfast/orders/**");
        badUrlReq.setTargetBaseUrl("ftp://orders.internal");
        ApiException badUrl = assertThrows(ApiException.class, () -> routeService.create(badUrlReq));
        assertEquals(HttpStatus.BAD_REQUEST, badUrl.getStatus());

        routeService.create(validRequest("orders", "/foodfast/orders/**"));
        ApiException duplicate = assertThrows(ApiException.class,
                () -> routeService.create(validRequest("orders", "/foodfast/orders/**")));
        assertEquals(HttpStatus.CONFLICT, duplicate.getStatus());
    }

    @Test
    void updateStatusChangeAndDeleteIncrementVersionsAndEmitEvents() {
        RouteResponse created = routeService.create(validRequest("orders", "/foodfast/orders/**"));

        RouteRequest renameIdReq = validRequest("different-id", "/foodfast/orders/**");
        ApiException immutableId = assertThrows(ApiException.class,
                () -> routeService.update(created.getId(), renameIdReq));
        assertEquals(HttpStatus.BAD_REQUEST, immutableId.getStatus());

        RouteRequest updateReq = validRequest("orders", "/foodfast/orders/**");
        updateReq.setName("Updated Orders");
        RouteResponse updated = routeService.update(created.getId(), updateReq);
        assertEquals(2L, updated.getConfigurationVersion());

        RouteStatusRequest statusReq = new RouteStatusRequest();
        statusReq.setActive(true);
        RouteResponse activated = routeService.changeStatus(created.getId(), statusReq);
        assertEquals(3L, activated.getConfigurationVersion());
        assertTrue(activated.isActive());

        routeService.delete(created.getId());
        assertTrue(routeStore.isEmpty());
        assertEquals(4, versions.size());
        assertEquals("DELETED", versions.get(3).getChangeType());
        assertEquals("DELETED:10:orders:v4", publishedEvents.get(3));
    }

    private RouteRequest validRequest(String routeId, String pathPattern) {
        HeaderRuleRequest rule = new HeaderRuleRequest();
        rule.setDirection("REQUEST");
        rule.setAction("ADD");
        rule.setHeaderName("X-Tenant");
        rule.setHeaderValue("foodfast");

        RouteRequest request = new RouteRequest();
        request.setRouteId(routeId);
        request.setName("FoodFast Orders");
        request.setPathPattern(pathPattern);
        request.setTargetBaseUrl("http://localhost:8090");
        request.setTargetPathPrefix("/orders");
        request.setRequestsPerMinute(100);
        request.setResponseTimeoutMs(2000);
        request.setIdempotencyEnabled(true);
        request.setActive(false);
        request.setAllowedMethods(Set.of("get", "post"));
        request.setHeaderRules(List.of(rule));
        return request;
    }
}
