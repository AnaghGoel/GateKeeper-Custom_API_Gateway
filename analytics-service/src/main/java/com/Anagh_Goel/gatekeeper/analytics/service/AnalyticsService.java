package com.Anagh_Goel.gatekeeper.analytics.service;

import com.Anagh_Goel.gatekeeper.analytics.document.AccessEventDocument;
import com.Anagh_Goel.gatekeeper.analytics.dto.responseDto.AccessEventResponse;
import com.Anagh_Goel.gatekeeper.analytics.dto.responseDto.AnalyticsSummaryResponse;
import com.Anagh_Goel.gatekeeper.analytics.dto.responseDto.PagedAccessEventsResponse;
import com.Anagh_Goel.gatekeeper.analytics.dto.responseDto.RouteAnalyticsResponse;
import com.Anagh_Goel.gatekeeper.analytics.exception.ApiException;
import lombok.Getter;
import lombok.Setter;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.ConditionalOperators;
import org.springframework.data.mongodb.core.aggregation.Fields;
import org.springframework.data.mongodb.core.aggregation.GroupOperation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
public class AnalyticsService {

    private static final int MAX_PAGE_SIZE = 100;

    private final MongoTemplate mongoTemplate;

    public AnalyticsService(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    public AnalyticsSummaryResponse getSummary(Long organizationId,
                                               String routeId,
                                               LocalDateTime from,
                                               LocalDateTime to) {
        Criteria criteria = buildCriteria(organizationId, routeId, null, null, from, to);

        Aggregation summaryAgg = Aggregation.newAggregation(
                Aggregation.match(criteria),
                applyTrafficMetrics(Aggregation.group())
        );

        SummaryAggregate agg = mongoTemplate
                .aggregate(summaryAgg, AccessEventDocument.class, SummaryAggregate.class)
                .getUniqueMappedResult();

        Map<String, Long> outcomes = getOutcomeBreakdown(criteria);

        if (agg == null) {
            return new AnalyticsSummaryResponse(
                    organizationId, from, to, 0L, 0L, 0L, 0L, 0L, 0L, 0.0, 0L, outcomes);
        }

        return new AnalyticsSummaryResponse(
                organizationId,
                from,
                to,
                agg.getTotalRequests(),
                agg.getSuccessCount(),
                agg.getClientErrorCount(),
                agg.getServerErrorCount(),
                agg.getRateLimitedCount(),
                agg.getIdempotencyReplayedCount(),
                roundTwoDecimals(agg.getAvgDurationMs()),
                agg.getMaxDurationMs(),
                outcomes
        );
    }

    public List<RouteAnalyticsResponse> getRouteBreakdown(Long organizationId,
                                                          LocalDateTime from,
                                                          LocalDateTime to) {
        Criteria criteria = buildCriteria(organizationId, null, null, null, from, to);
        criteria.and("routeId").ne(null);

        Aggregation routeAgg = Aggregation.newAggregation(
                Aggregation.match(criteria),
                applyTrafficMetrics(Aggregation.group(Fields.fields("organizationId", "routeId"))),
                Aggregation.sort(Sort.Direction.DESC, "totalRequests")
        );

        List<RouteAggregate> mapped = mongoTemplate
                .aggregate(routeAgg, AccessEventDocument.class, RouteAggregate.class)
                .getMappedResults();

        List<RouteAnalyticsResponse> results = new ArrayList<>(mapped.size());
        for (RouteAggregate item : mapped) {
            results.add(new RouteAnalyticsResponse(
                    item.getOrganizationId(),
                    item.getRouteId(),
                    item.getTotalRequests(),
                    item.getSuccessCount(),
                    item.getClientErrorCount(),
                    item.getServerErrorCount(),
                    item.getRateLimitedCount(),
                    item.getIdempotencyReplayedCount(),
                    roundTwoDecimals(item.getAvgDurationMs()),
                    item.getMaxDurationMs()
            ));
        }
        return results;
    }

    public PagedAccessEventsResponse getEvents(Long organizationId,
                                               String routeId,
                                               String outcome,
                                               Integer statusCode,
                                               LocalDateTime from,
                                               LocalDateTime to,
                                               int page,
                                               int size) {
        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);

        Criteria criteria = buildCriteria(organizationId, routeId, outcome, statusCode, from, to);

        long totalElements = mongoTemplate.count(Query.query(criteria), AccessEventDocument.class);
        Query pagedQuery = Query.query(criteria)
                .with(Sort.by(Sort.Direction.DESC, "occurredAt"))
                .with(PageRequest.of(safePage, safeSize));

        List<AccessEventDocument> docs = mongoTemplate.find(pagedQuery, AccessEventDocument.class);
        List<AccessEventResponse> content = docs.stream().map(AccessEventResponse::from).toList();
        int totalPages = (int) Math.ceil((double) totalElements / safeSize);

        return new PagedAccessEventsResponse(content, safePage, safeSize, totalElements, totalPages);
    }

    private Map<String, Long> getOutcomeBreakdown(Criteria criteria) {
        Aggregation outcomeAgg = Aggregation.newAggregation(
                Aggregation.match(criteria),
                Aggregation.group("outcome").count().as("count"),
                Aggregation.sort(Sort.Direction.DESC, "count")
        );

        List<OutcomeCount> counts = mongoTemplate
                .aggregate(outcomeAgg, AccessEventDocument.class, OutcomeCount.class)
                .getMappedResults();

        Map<String, Long> breakdown = new LinkedHashMap<>();
        for (OutcomeCount entry : counts) {
            String key = entry.getId() == null ? "UNKNOWN" : entry.getId();
            breakdown.put(key, entry.getCount());
        }
        return breakdown;
    }

    private GroupOperation applyTrafficMetrics(GroupOperation group) {
        return group
                .count().as("totalRequests")
                .sum(ConditionalOperators.when(Criteria.where("statusCode").lt(400)).then(1).otherwise(0))
                .as("successCount")
                .sum(ConditionalOperators.when(new Criteria().andOperator(
                        Criteria.where("statusCode").gte(400),
                        Criteria.where("statusCode").lt(500)))
                        .then(1).otherwise(0))
                .as("clientErrorCount")
                .sum(ConditionalOperators.when(Criteria.where("statusCode").gte(500)).then(1).otherwise(0))
                .as("serverErrorCount")
                .sum(ConditionalOperators.when(Criteria.where("rateLimited").is(true)).then(1).otherwise(0))
                .as("rateLimitedCount")
                .sum(ConditionalOperators.when(Criteria.where("idempotencyReplayed").is(true)).then(1).otherwise(0))
                .as("idempotencyReplayedCount")
                .avg("durationMs").as("avgDurationMs")
                .max("durationMs").as("maxDurationMs");
    }

    Criteria buildCriteria(Long organizationId,
                           String routeId,
                           String outcome,
                           Integer statusCode,
                           LocalDateTime from,
                           LocalDateTime to) {
        if (from != null && to != null && from.isAfter(to)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "'from' timestamp must not be after 'to'");
        }

        List<Criteria> filters = new ArrayList<>();
        if (organizationId != null) {
            filters.add(Criteria.where("organizationId").is(organizationId));
        }
        if (routeId != null && !routeId.isBlank()) {
            filters.add(Criteria.where("routeId").is(routeId.trim()));
        }
        if (outcome != null && !outcome.isBlank()) {
            filters.add(Criteria.where("outcome").is(outcome.trim().toUpperCase(Locale.ENGLISH)));
        }
        if (statusCode != null) {
            filters.add(Criteria.where("statusCode").is(statusCode));
        }
        if (from != null && to != null) {
            filters.add(Criteria.where("occurredAt").gte(from).lte(to));
        } else if (from != null) {
            filters.add(Criteria.where("occurredAt").gte(from));
        } else if (to != null) {
            filters.add(Criteria.where("occurredAt").lte(to));
        }

        if (filters.isEmpty()) {
            return new Criteria();
        }
        if (filters.size() == 1) {
            return filters.get(0);
        }
        return new Criteria().andOperator(filters.toArray(new Criteria[0]));
    }

    private double roundTwoDecimals(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    @Getter
    @Setter
    static class SummaryAggregate {
        private long totalRequests;
        private long successCount;
        private long clientErrorCount;
        private long serverErrorCount;
        private long rateLimitedCount;
        private long idempotencyReplayedCount;
        private double avgDurationMs;
        private long maxDurationMs;
    }

    @Getter
    @Setter
    static class RouteAggregate extends SummaryAggregate {
        private Long organizationId;
        private String routeId;
    }

    @Getter
    @Setter
    static class OutcomeCount {
        private String id;
        private long count;
    }
}
