package com.Anagh_Goel.gatekeeper.gateway.event;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Publishes gateway request access events asynchronously to Kafka.
 */
@Service
public class AccessEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(AccessEventPublisher.class);

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final String topic;

    public AccessEventPublisher(KafkaTemplate<String, String> kafkaTemplate,
                                ObjectMapper objectMapper,
                                @Value("${gateway.kafka.access-events-topic}") String topic) {
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.topic = topic;
    }

    @Async
    public void publish(GatewayAccessEvent event) {
        String key = (event.getOrganizationId() == null ? "unmatched" : event.getOrganizationId())
                + ":" + (event.getRouteId() == null ? "none" : event.getRouteId());
        try {
            String payload = objectMapper.writeValueAsString(event);
            kafkaTemplate.send(topic, key, payload).whenComplete((result, exception) -> {
                if (exception != null) {
                    log.warn("Failed to publish gateway access event {} to Kafka", event.getEventId(), exception);
                }
            });
        } catch (Exception exception) {
            log.warn("Could not serialize gateway access event {}", event.getEventId(), exception);
        }
    }
}
