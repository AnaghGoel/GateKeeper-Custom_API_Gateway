package com.Anagh_Goel.gatekeeper.analytics.dto.responseDto;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.Map;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class AnalyticsSummaryResponse {

    private Long organizationId;
    private LocalDateTime from;
    private LocalDateTime to;
    private long totalRequests;
    private long successCount;
    private long clientErrorCount;
    private long serverErrorCount;
    private long rateLimitedCount;
    private long idempotencyReplayedCount;
    private double avgDurationMs;
    private long maxDurationMs;
    private Map<String, Long> outcomeBreakdown;
}
