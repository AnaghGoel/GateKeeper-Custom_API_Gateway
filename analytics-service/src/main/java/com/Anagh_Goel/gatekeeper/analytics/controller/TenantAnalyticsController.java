package com.Anagh_Goel.gatekeeper.analytics.controller;

import com.Anagh_Goel.gatekeeper.analytics.dto.responseDto.AnalyticsSummaryResponse;
import com.Anagh_Goel.gatekeeper.analytics.dto.responseDto.PagedAccessEventsResponse;
import com.Anagh_Goel.gatekeeper.analytics.dto.responseDto.RouteAnalyticsResponse;
import com.Anagh_Goel.gatekeeper.analytics.service.AnalyticsService;
import com.Anagh_Goel.gatekeeper.analytics.service.TenantContext;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.List;

@RestController
@RequestMapping("/api/analytics/tenant")
public class TenantAnalyticsController {

    private final AnalyticsService analyticsService;
    private final TenantContext tenantContext;

    public TenantAnalyticsController(AnalyticsService analyticsService, TenantContext tenantContext) {
        this.analyticsService = analyticsService;
        this.tenantContext = tenantContext;
    }

    @GetMapping("/summary")
    public ResponseEntity<AnalyticsSummaryResponse> summary(
            @RequestParam(required = false) String routeId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to) {
        Long organizationId = tenantContext.getOrganizationId();
        return ResponseEntity.ok(analyticsService.getSummary(organizationId, routeId, from, to));
    }

    @GetMapping("/routes")
    public ResponseEntity<List<RouteAnalyticsResponse>> routes(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to) {
        Long organizationId = tenantContext.getOrganizationId();
        return ResponseEntity.ok(analyticsService.getRouteBreakdown(organizationId, from, to));
    }

    @GetMapping("/events")
    public ResponseEntity<PagedAccessEventsResponse> events(
            @RequestParam(required = false) String routeId,
            @RequestParam(required = false) String outcome,
            @RequestParam(required = false) Integer statusCode,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Long organizationId = tenantContext.getOrganizationId();
        return ResponseEntity.ok(analyticsService.getEvents(
                organizationId, routeId, outcome, statusCode, from, to, page, size));
    }
}
