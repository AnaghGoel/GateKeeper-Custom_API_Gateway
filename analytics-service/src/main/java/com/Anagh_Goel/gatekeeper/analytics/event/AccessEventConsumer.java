package com.Anagh_Goel.gatekeeper.analytics.event;

import com.Anagh_Goel.gatekeeper.analytics.document.AccessEventDocument;
import com.Anagh_Goel.gatekeeper.analytics.repository.AccessEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Consumes gateway access events from Kafka and persists them to MongoDB.
 */
@Component
public class AccessEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(AccessEventConsumer.class);

    private final AccessEventRepository repository;
    private final ObjectMapper objectMapper;

    public AccessEventConsumer(AccessEventRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(topics = "${gateway.kafka.access-events-topic}",
            groupId = "${gateway.kafka.access-events-group}")
    public void onAccessEvent(String payload) {
        if (payload == null || payload.isBlank()) {
            return;
        }

        GatewayAccessEventPayload event;
        try {
            event = objectMapper.readValue(payload, GatewayAccessEventPayload.class);
        } catch (Exception exception) {
            log.warn("Skipping malformed gateway access event payload", exception);
            return;
        }

        AccessEventDocument document = toDocument(event);
        repository.save(document);
    }

    AccessEventDocument toDocument(GatewayAccessEventPayload event) {
        AccessEventDocument document = new AccessEventDocument();
        String id = event.getEventId() != null && !event.getEventId().isBlank()
                ? event.getEventId()
                : UUID.randomUUID().toString();
        document.setId(id);
        document.setCorrelationId(event.getCorrelationId());
        document.setOrganizationId(event.getOrganizationId());
        document.setRouteId(event.getRouteId());
        document.setHttpMethod(event.getHttpMethod());
        document.setRequestPath(event.getRequestPath());
        document.setTargetUrl(event.getTargetUrl());
        document.setStatusCode(event.getStatusCode());
        document.setOutcome(event.getOutcome());
        document.setRateLimited(event.isRateLimited());
        document.setIdempotencyReplayed(event.isIdempotencyReplayed());
        document.setDurationMs(event.getDurationMs());
        document.setClientIp(event.getClientIp());
        document.setOccurredAt(event.getOccurredAt() != null ? event.getOccurredAt() : LocalDateTime.now());
        return document;
    }
}
