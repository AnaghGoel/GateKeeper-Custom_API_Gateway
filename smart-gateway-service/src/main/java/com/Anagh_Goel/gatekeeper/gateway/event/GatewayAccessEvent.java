package com.Anagh_Goel.gatekeeper.gateway.event;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class GatewayAccessEvent {

    private String eventId;
    private String correlationId;
    private Long organizationId;
    private String routeId;
    private String httpMethod;
    private String requestPath;
    private String targetUrl;
    private int statusCode;
    private String outcome;
    private boolean rateLimited;
    private boolean idempotencyReplayed;
    private long durationMs;
    private String clientIp;
    private LocalDateTime occurredAt;
}
