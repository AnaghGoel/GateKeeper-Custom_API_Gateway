package com.Anagh_Goel.gatekeeper.gateway.service;

import com.Anagh_Goel.gatekeeper.gateway.dto.GatewayRoute;
import com.Anagh_Goel.gatekeeper.gateway.exception.GatewayPolicyException;
import com.Anagh_Goel.gatekeeper.gateway.model.IdempotencyResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class IdempotencyServiceTest {

    private InMemoryRedisTemplate redisTemplate;
    private IdempotencyService idempotencyService;

    @BeforeEach
    void setUp() {
        redisTemplate = new InMemoryRedisTemplate();
        idempotencyService = new IdempotencyService(redisTemplate, new ObjectMapper(), 86400);
    }

    @Test
    void missingKeyThrowsBadRequest() {
        GatewayRoute route = sampleRoute();
        GatewayPolicyException ex = assertThrows(GatewayPolicyException.class,
                () -> idempotencyService.acquireOrReplay(route, "  ", "hash1"));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
        assertEquals("IDEMPOTENCY_KEY_MISSING", ex.getOutcome());
    }

    @Test
    void inProgressConflictAndReplayFlow() {
        GatewayRoute route = sampleRoute();
        String hash = idempotencyService.computeRequestHash(
                "POST", "/acme/orders", null, "{\"a\":1}".getBytes(StandardCharsets.UTF_8));

        IdempotencyResult first = idempotencyService.acquireOrReplay(route, "key-1", hash);
        assertFalse(first.isReplayed());

        GatewayPolicyException inProgress = assertThrows(GatewayPolicyException.class,
                () -> idempotencyService.acquireOrReplay(route, "key-1", hash));
        assertEquals(HttpStatus.CONFLICT, inProgress.getStatus());
        assertEquals("IDEMPOTENCY_CONFLICT", inProgress.getOutcome());

        HttpHeaders headers = new HttpHeaders();
        headers.add("Content-Type", "application/json");
        idempotencyService.complete(first.getKey(), hash, 201, headers, "{\"id\":99}".getBytes(StandardCharsets.UTF_8));

        IdempotencyResult replay = idempotencyService.acquireOrReplay(route, "key-1", hash);
        assertTrue(replay.isReplayed());
        assertEquals(201, replay.getCachedResponse().getStatusCode().value());
        assertEquals("true", replay.getCachedResponse().getHeaders().getFirst(IdempotencyService.REPLAYED_HEADER));
        assertEquals("{\"id\":99}", new String(replay.getCachedResponse().getBody(), StandardCharsets.UTF_8));
    }

    @Test
    void differentPayloadWithSameKeyThrowsConflict() {
        GatewayRoute route = sampleRoute();
        IdempotencyResult first = idempotencyService.acquireOrReplay(route, "key-2", "hash-a");
        idempotencyService.complete(first.getKey(), "hash-a", 200, new HttpHeaders(), new byte[0]);

        GatewayPolicyException reused = assertThrows(GatewayPolicyException.class,
                () -> idempotencyService.acquireOrReplay(route, "key-2", "hash-b"));
        assertEquals(HttpStatus.CONFLICT, reused.getStatus());
        assertEquals("IDEMPOTENCY_KEY_REUSED", reused.getOutcome());
    }

    @Test
    void redisFailureFailsClosedWithServiceUnavailable() {
        redisTemplate.failOperations = true;

        GatewayPolicyException ex = assertThrows(GatewayPolicyException.class,
                () -> idempotencyService.acquireOrReplay(sampleRoute(), "key-3", "hash"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex.getStatus());
        assertEquals("POLICY_UNAVAILABLE", ex.getOutcome());
    }

    @Test
    void releaseRemovesInProgressLock() {
        GatewayRoute route = sampleRoute();
        IdempotencyResult first = idempotencyService.acquireOrReplay(route, "key-4", "hash-x");
        assertTrue(redisTemplate.store.containsKey(first.getKey()));

        idempotencyService.release(first.getKey());
        assertFalse(redisTemplate.store.containsKey(first.getKey()));
    }

    private GatewayRoute sampleRoute() {
        GatewayRoute route = new GatewayRoute();
        route.setOrganizationId(1L);
        route.setRouteId("orders-create");
        route.setResponseTimeoutMs(2000);
        return route;
    }

    static class InMemoryRedisTemplate extends StringRedisTemplate {
        final Map<String, String> store = new HashMap<>();
        boolean failOperations = false;

        @SuppressWarnings("unchecked")
        private final ValueOperations<String, String> valueOps = (ValueOperations<String, String>) Proxy.newProxyInstance(
                ValueOperations.class.getClassLoader(),
                new Class<?>[]{ValueOperations.class},
                (proxy, method, args) -> {
                    if (failOperations) {
                        throw new RuntimeException("Redis down");
                    }
                    return switch (method.getName()) {
                        case "setIfAbsent" -> {
                            String key = (String) args[0];
                            if (store.containsKey(key)) {
                                yield false;
                            }
                            store.put(key, (String) args[1]);
                            yield true;
                        }
                        case "get" -> store.get((String) args[0]);
                        case "set" -> {
                            store.put((String) args[0], (String) args[1]);
                            yield null;
                        }
                        default -> throw new UnsupportedOperationException(method.getName());
                    };
                });

        @Override
        public ValueOperations<String, String> opsForValue() {
            return valueOps;
        }

        @Override
        public Boolean delete(String key) {
            return store.remove(key) != null;
        }
    }
}
