package com.Anagh_Goel.gatekeeper.gateway.service;

import com.Anagh_Goel.gatekeeper.gateway.dto.GatewayRoute;
import com.Anagh_Goel.gatekeeper.gateway.dto.HeaderRule;
import com.Anagh_Goel.gatekeeper.gateway.event.AccessEventPublisher;
import com.Anagh_Goel.gatekeeper.gateway.event.GatewayAccessEvent;
import com.Anagh_Goel.gatekeeper.gateway.exception.GatewayPolicyException;
import com.Anagh_Goel.gatekeeper.gateway.model.RateLimitResult;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class GatewayServiceTest {

    private RouteRegistry routeRegistry;
    private StubRateLimitService rateLimitService;
    private RecordingAccessEventPublisher accessEventPublisher;
    private GatewayService gatewayService;
    private HttpServer upstreamServer;
    private int upstreamPort;

    @BeforeEach
    void setUp() throws IOException {
        routeRegistry = new RouteRegistry();
        rateLimitService = new StubRateLimitService();
        accessEventPublisher = new RecordingAccessEventPublisher();

        ObjectMapper objectMapper = new ObjectMapper();
        IdempotencyService idempotencyService = new IdempotencyService(
                new IdempotencyServiceTest.InMemoryRedisTemplate(), objectMapper, 86400);
        gatewayService = new GatewayService(
                routeRegistry, objectMapper, rateLimitService, idempotencyService, accessEventPublisher);

        upstreamServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstreamPort = upstreamServer.getAddress().getPort();
        upstreamServer.start();
    }

    @AfterEach
    void tearDown() {
        if (upstreamServer != null) {
            upstreamServer.stop(0);
        }
    }

    @Test
    void unmatchedRouteReturns404AndPublishesEvent() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/unknown/path");
        ResponseEntity<byte[]> response = gatewayService.handle(request);

        assertEquals(404, response.getStatusCode().value());
        GatewayAccessEvent event = accessEventPublisher.lastEvent();
        assertEquals("ROUTE_NOT_FOUND", event.getOutcome());
        assertEquals(404, event.getStatusCode());
    }

    @Test
    void disallowedMethodReturns405WithAllowHeader() {
        routeRegistry.replaceAll(List.of(buildRoute("/acme/orders/**", "/v1/orders", Set.of("GET"), false, 2000)));
        MockHttpServletRequest request = new MockHttpServletRequest("DELETE", "/acme/orders/1");

        ResponseEntity<byte[]> response = gatewayService.handle(request);

        assertEquals(405, response.getStatusCode().value());
        assertEquals("GET", response.getHeaders().getFirst("Allow"));
        assertEquals("METHOD_NOT_ALLOWED", accessEventPublisher.lastEvent().getOutcome());
    }

    @Test
    void rateLimitExceededReturns429WithRetryAfter() {
        routeRegistry.replaceAll(List.of(buildRoute("/acme/orders/**", "/v1/orders", Set.of("GET"), false, 2000)));
        rateLimitService.behavior = () -> new RateLimitResult(false, 10, 0, 42);

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/acme/orders/1");
        ResponseEntity<byte[]> response = gatewayService.handle(request);

        assertEquals(429, response.getStatusCode().value());
        assertEquals("42", response.getHeaders().getFirst("Retry-After"));
        GatewayAccessEvent event = accessEventPublisher.lastEvent();
        assertTrue(event.isRateLimited());
        assertEquals("RATE_LIMITED", event.getOutcome());
    }

    @Test
    void proxiesGetRequestRewritesPathAndAppliesHeaderRules() {
        AtomicReference<String> receivedPath = new AtomicReference<>();
        AtomicReference<String> receivedAddedHeader = new AtomicReference<>();
        AtomicReference<String> receivedRemovedHeader = new AtomicReference<>();

        upstreamServer.createContext("/v1/orders", exchange -> {
            String query = exchange.getRequestURI().getRawQuery();
            receivedPath.set(exchange.getRequestURI().getRawPath() + (query == null ? "" : "?" + query));
            receivedAddedHeader.set(exchange.getRequestHeaders().getFirst("X-Tenant-Source"));
            receivedRemovedHeader.set(exchange.getRequestHeaders().getFirst("X-Secret"));

            exchange.getResponseHeaders().add("X-Upstream-Secret", "drop-me");
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            byte[] body = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });

        GatewayRoute route = buildRoute("/acme/orders/**", "/v1/orders", Set.of("GET"), false, 2000);
        route.setHeaderRules(List.of(
                rule("REQUEST", "ADD", "X-Tenant-Source", "gatekeeper"),
                rule("REQUEST", "REMOVE", "X-Secret", null),
                rule("RESPONSE", "REMOVE", "X-Upstream-Secret", null),
                rule("RESPONSE", "ADD", "X-Gateway-Handled", "true")
        ));
        routeRegistry.replaceAll(List.of(route));
        rateLimitService.behavior = () -> new RateLimitResult(true, 100, 99, 60);

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/acme/orders/42");
        request.setQueryString("expand=true");
        request.addHeader("X-Secret", "should-be-removed");
        request.addHeader("X-Correlation-ID", "corr-123");

        ResponseEntity<byte[]> response = gatewayService.handle(request);

        assertEquals(200, response.getStatusCode().value());
        assertEquals("/v1/orders/42?expand=true", receivedPath.get());
        assertEquals("gatekeeper", receivedAddedHeader.get());
        assertNull(receivedRemovedHeader.get());

        assertNull(response.getHeaders().getFirst("X-Upstream-Secret"));
        assertEquals("true", response.getHeaders().getFirst("X-Gateway-Handled"));
        assertEquals("corr-123", response.getHeaders().getFirst("X-Correlation-ID"));
        assertEquals("100", response.getHeaders().getFirst("X-RateLimit-Limit"));
        assertEquals("99", response.getHeaders().getFirst("X-RateLimit-Remaining"));
        assertEquals("{\"status\":\"ok\"}", new String(response.getBody(), StandardCharsets.UTF_8));

        GatewayAccessEvent event = accessEventPublisher.lastEvent();
        assertEquals("SUCCESS", event.getOutcome());
        assertEquals(200, event.getStatusCode());
    }

    @Test
    void idempotentPostReplaysCachedResponseWithoutCallingUpstreamTwice() {
        AtomicInteger calls = new AtomicInteger(0);
        upstreamServer.createContext("/v1/orders", exchange -> {
            int count = calls.incrementAndGet();
            byte[] body = ("{\"attempt\":" + count + "}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(201, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });

        routeRegistry.replaceAll(List.of(buildRoute("/acme/orders/**", "/v1/orders", Set.of("POST"), true, 2000)));
        rateLimitService.behavior = RateLimitResult::skipped;

        MockHttpServletRequest missingKey = new MockHttpServletRequest("POST", "/acme/orders");
        missingKey.setContent("{\"item\":1}".getBytes(StandardCharsets.UTF_8));
        assertEquals(400, gatewayService.handle(missingKey).getStatusCode().value());

        MockHttpServletRequest first = new MockHttpServletRequest("POST", "/acme/orders");
        first.addHeader("Idempotency-Key", "order-abc");
        first.setContent("{\"item\":1}".getBytes(StandardCharsets.UTF_8));
        ResponseEntity<byte[]> firstResp = gatewayService.handle(first);

        assertEquals(201, firstResp.getStatusCode().value());
        assertEquals("{\"attempt\":1}", new String(firstResp.getBody(), StandardCharsets.UTF_8));
        assertNull(firstResp.getHeaders().getFirst(IdempotencyService.REPLAYED_HEADER));

        MockHttpServletRequest replay = new MockHttpServletRequest("POST", "/acme/orders");
        replay.addHeader("Idempotency-Key", "order-abc");
        replay.setContent("{\"item\":1}".getBytes(StandardCharsets.UTF_8));
        ResponseEntity<byte[]> replayResp = gatewayService.handle(replay);

        assertEquals(201, replayResp.getStatusCode().value());
        assertEquals("{\"attempt\":1}", new String(replayResp.getBody(), StandardCharsets.UTF_8));
        assertEquals("true", replayResp.getHeaders().getFirst(IdempotencyService.REPLAYED_HEADER));
        assertEquals(1, calls.get());
        assertEquals("IDEMPOTENT_REPLAY", accessEventPublisher.lastEvent().getOutcome());
    }

    @Test
    void upstreamTimeoutReturns504AndReleasesIdempotencyLock() {
        upstreamServer.createContext("/v1/slow", exchange -> {
            try {
                Thread.sleep(350);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "late".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });

        routeRegistry.replaceAll(List.of(buildRoute("/acme/slow/**", "/v1/slow", Set.of("POST"), true, 100)));
        rateLimitService.behavior = RateLimitResult::skipped;

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/acme/slow");
        req.addHeader("Idempotency-Key", "retry-me");
        req.setContent("{}".getBytes(StandardCharsets.UTF_8));

        ResponseEntity<byte[]> response = gatewayService.handle(req);
        assertEquals(504, response.getStatusCode().value());
        assertEquals("TARGET_TIMEOUT", accessEventPublisher.lastEvent().getOutcome());

        // Lock should have been released, so a retry does not hit 409 CONFLICT.
        MockHttpServletRequest retry = new MockHttpServletRequest("POST", "/acme/slow");
        retry.addHeader("Idempotency-Key", "retry-me");
        retry.setContent("{}".getBytes(StandardCharsets.UTF_8));
        assertEquals(504, gatewayService.handle(retry).getStatusCode().value());
    }

    @Test
    void policyExceptionReturnsStructuredError() {
        routeRegistry.replaceAll(List.of(buildRoute("/acme/orders/**", "/v1/orders", Set.of("GET"), false, 2000)));
        rateLimitService.behavior = () -> {
            throw new GatewayPolicyException(HttpStatus.SERVICE_UNAVAILABLE, "Rate limiting down", "POLICY_UNAVAILABLE");
        };

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/acme/orders/1");
        ResponseEntity<byte[]> response = gatewayService.handle(req);

        assertEquals(503, response.getStatusCode().value());
        assertEquals("POLICY_UNAVAILABLE", accessEventPublisher.lastEvent().getOutcome());
    }

    @Test
    void unreachableUpstreamReturns502AndReleasesIdempotencyLock() throws IOException {
        int closedPort;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        GatewayRoute route = buildRoute("/acme/down/**", "/v1/down", Set.of("POST"), true, 1000);
        route.setTargetBaseUrl("http://127.0.0.1:" + closedPort);
        routeRegistry.replaceAll(List.of(route));
        rateLimitService.behavior = RateLimitResult::skipped;

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/acme/down");
        req.addHeader("Idempotency-Key", "down-1");
        req.setContent("{}".getBytes(StandardCharsets.UTF_8));
        assertEquals(502, gatewayService.handle(req).getStatusCode().value());
        assertEquals("TARGET_ERROR", accessEventPublisher.lastEvent().getOutcome());

        // Lock released, retry still reaches upstream attempt rather than 409.
        MockHttpServletRequest retry = new MockHttpServletRequest("POST", "/acme/down");
        retry.addHeader("Idempotency-Key", "down-1");
        retry.setContent("{}".getBytes(StandardCharsets.UTF_8));
        assertEquals(502, gatewayService.handle(retry).getStatusCode().value());
    }

    @Test
    void buildTargetUriHandlesRootAndPrefixedTargets() {
        GatewayRoute rootTarget = buildRoute("/acme/**", "/", Set.of("GET"), false, 1000);
        rootTarget.setTargetBaseUrl("http://upstream:9000/");
        routeRegistry.replaceAll(List.of(rootTarget));

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/acme/users/7");
        req.setQueryString("active=true");
        var compiled = routeRegistry.find("/acme/users/7").orElseThrow();
        assertEquals("http://upstream:9000/users/7?active=true",
                gatewayService.buildTargetUri(compiled, req).toString());
    }

    private GatewayRoute buildRoute(String pathPattern,
                                    String targetPathPrefix,
                                    Set<String> allowedMethods,
                                    boolean idempotencyEnabled,
                                    int timeoutMs) {
        GatewayRoute route = new GatewayRoute();
        route.setId(1L);
        route.setOrganizationId(10L);
        route.setRouteId("route-1");
        route.setName("Test Route");
        route.setPathPattern(pathPattern);
        route.setTargetBaseUrl("http://127.0.0.1:" + upstreamPort);
        route.setTargetPathPrefix(targetPathPrefix);
        route.setAllowedMethods(allowedMethods);
        route.setIdempotencyEnabled(idempotencyEnabled);
        route.setResponseTimeoutMs(timeoutMs);
        route.setActive(true);
        return route;
    }

    private HeaderRule rule(String direction, String action, String name, String value) {
        HeaderRule rule = new HeaderRule();
        rule.setDirection(direction);
        rule.setAction(action);
        rule.setHeaderName(name);
        rule.setHeaderValue(value);
        return rule;
    }

    private static class StubRateLimitService extends RateLimitService {
        Supplier<RateLimitResult> behavior = RateLimitResult::skipped;

        StubRateLimitService() {
            super(null);
        }

        @Override
        public RateLimitResult check(GatewayRoute route, String clientIp) {
            return behavior.get();
        }
    }

    private static class RecordingAccessEventPublisher extends AccessEventPublisher {
        final List<GatewayAccessEvent> events = new ArrayList<>();

        RecordingAccessEventPublisher() {
            super(null, null, "gateway-access-events");
        }

        @Override
        public void publish(GatewayAccessEvent event) {
            events.add(event);
        }

        GatewayAccessEvent lastEvent() {
            assertFalse(events.isEmpty());
            return events.get(events.size() - 1);
        }
    }
}
