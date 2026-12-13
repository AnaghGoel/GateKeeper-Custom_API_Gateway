package com.Anagh_Goel.gatekeeper.analytics.event;

import com.Anagh_Goel.gatekeeper.analytics.document.AccessEventDocument;
import com.Anagh_Goel.gatekeeper.analytics.repository.AccessEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AccessEventConsumerTest {

    private Map<String, AccessEventDocument> store;
    private AccessEventConsumer consumer;

    @BeforeEach
    void setUp() {
        store = new LinkedHashMap<>();
        AccessEventRepository repository = (AccessEventRepository) Proxy.newProxyInstance(
                AccessEventRepository.class.getClassLoader(),
                new Class<?>[]{AccessEventRepository.class},
                (proxy, method, args) -> {
                    if ("save".equals(method.getName())) {
                        AccessEventDocument doc = (AccessEventDocument) args[0];
                        store.put(doc.getId(), doc);
                        return doc;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        consumer = new AccessEventConsumer(repository, new ObjectMapper());
    }

    @Test
    void consumesValidJsonAndSavesIdempotentlyByEventId() {
        String json = """
                {
                  "eventId": "evt-100",
                  "correlationId": "corr-1",
                  "organizationId": 42,
                  "routeId": "orders-get",
                  "httpMethod": "GET",
                  "requestPath": "/acme/orders/1",
                  "targetUrl": "http://orders:8080/v1/orders/1",
                  "statusCode": 200,
                  "outcome": "SUCCESS",
                  "rateLimited": false,
                  "idempotencyReplayed": false,
                  "durationMs": 18,
                  "clientIp": "127.0.0.1",
                  "occurredAt": "2026-12-02T14:00:00"
                }
                """;

        consumer.onAccessEvent(json);
        consumer.onAccessEvent(json);

        assertEquals(1, store.size());
        AccessEventDocument saved = store.get("evt-100");
        assertNotNull(saved);
        assertEquals(42L, saved.getOrganizationId());
        assertEquals("orders-get", saved.getRouteId());
        assertEquals(200, saved.getStatusCode());
        assertEquals("SUCCESS", saved.getOutcome());
        assertEquals(18L, saved.getDurationMs());
    }

    @Test
    void skipsBlankOrMalformedPayloadsWithoutThrowing() {
        assertDoesNotThrow(() -> consumer.onAccessEvent("   "));
        assertDoesNotThrow(() -> consumer.onAccessEvent("{not-valid-json"));
        assertTrue(store.isEmpty());
    }

    @Test
    void populatesFallbackEventIdAndTimestampWhenMissing() {
        consumer.onAccessEvent("""
                {
                  "organizationId": 7,
                  "statusCode": 404,
                  "outcome": "ROUTE_NOT_FOUND"
                }
                """);

        assertEquals(1, store.size());
        AccessEventDocument saved = store.values().iterator().next();
        assertNotNull(saved.getId());
        assertFalse(saved.getId().isBlank());
        assertNotNull(saved.getOccurredAt());
    }
}
