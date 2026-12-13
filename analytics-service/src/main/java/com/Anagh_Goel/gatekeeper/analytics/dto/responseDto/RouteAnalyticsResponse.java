package com.Anagh_Goel.gatekeeper.analytics.dto.responseDto;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class RouteAnalyticsResponse {

    private Long organizationId;
    private String routeId;
    private long totalRequests;
    private long successCount;
    private long clientErrorCount;
    private long serverErrorCount;
    private long rateLimitedCount;
    private long idempotencyReplayedCount;
    private double avgDurationMs;
    private long maxDurationMs;
}
