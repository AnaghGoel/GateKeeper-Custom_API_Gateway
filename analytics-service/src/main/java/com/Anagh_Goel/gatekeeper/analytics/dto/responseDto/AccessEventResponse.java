package com.Anagh_Goel.gatekeeper.analytics.dto.responseDto;

import com.Anagh_Goel.gatekeeper.analytics.document.AccessEventDocument;
import lombok.AllArgsConstructor;
import lombok.Getter;

import java.time.LocalDateTime;

@Getter
@AllArgsConstructor
public class AccessEventResponse {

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

    public static AccessEventResponse from(AccessEventDocument doc) {
        return new AccessEventResponse(
                doc.getId(),
                doc.getCorrelationId(),
                doc.getOrganizationId(),
                doc.getRouteId(),
                doc.getHttpMethod(),
                doc.getRequestPath(),
                doc.getTargetUrl(),
                doc.getStatusCode(),
                doc.getOutcome(),
                doc.isRateLimited(),
                doc.isIdempotencyReplayed(),
                doc.getDurationMs(),
                doc.getClientIp(),
                doc.getOccurredAt()
        );
    }
}
