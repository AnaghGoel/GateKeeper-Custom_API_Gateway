package com.Anagh_Goel.gatekeeper.analytics.service;

import com.Anagh_Goel.gatekeeper.analytics.document.AccessEventDocument;
import com.Anagh_Goel.gatekeeper.analytics.dto.responseDto.AnalyticsSummaryResponse;
import com.Anagh_Goel.gatekeeper.analytics.dto.responseDto.PagedAccessEventsResponse;
import com.Anagh_Goel.gatekeeper.analytics.dto.responseDto.RouteAnalyticsResponse;
import com.Anagh_Goel.gatekeeper.analytics.exception.ApiException;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationResults;
import org.springframework.data.mongodb.core.convert.MappingMongoConverter;
import org.springframework.data.mongodb.core.convert.NoOpDbRefResolver;
import org.springframework.data.mongodb.core.mapping.MongoMappingContext;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpStatus;

import java.lang.reflect.Proxy;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AnalyticsServiceTest {

    private StubMongoTemplate mongoTemplate;
    private AnalyticsService analyticsService;

    @BeforeEach
    void setUp() {
        mongoTemplate = new StubMongoTemplate();
        analyticsService = new AnalyticsService(mongoTemplate);
    }

    @Test
    void invalidTimeRangeThrowsBadRequest() {
        LocalDateTime from = LocalDateTime.of(2026, 12, 2, 12, 0);
        LocalDateTime to = LocalDateTime.of(2026, 12, 2, 11, 0);

        ApiException ex = assertThrows(ApiException.class,
                () -> analyticsService.buildCriteria(1L, null, null, null, from, to));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
    }

    @Test
    void summaryHandlesEmptyResultsCleanly() {
        AnalyticsSummaryResponse summary = analyticsService.getSummary(5L, null, null, null);
        assertEquals(5L, summary.getOrganizationId());
        assertEquals(0L, summary.getTotalRequests());
        assertEquals(0.0, summary.getAvgDurationMs());
        assertTrue(summary.getOutcomeBreakdown().isEmpty());
    }

    @Test
    void summaryMapsAggregationAndOutcomeBreakdown() {
        AnalyticsService.SummaryAggregate agg = new AnalyticsService.SummaryAggregate();
        agg.setTotalRequests(10);
        agg.setSuccessCount(7);
        agg.setClientErrorCount(2);
        agg.setServerErrorCount(1);
        agg.setRateLimitedCount(1);
        agg.setIdempotencyReplayedCount(2);
        agg.setAvgDurationMs(14.567);
        agg.setMaxDurationMs(80);
        mongoTemplate.summaryResults = List.of(agg);

        AnalyticsService.OutcomeCount ok = new AnalyticsService.OutcomeCount();
        ok.setId("SUCCESS");
        ok.setCount(7);
        AnalyticsService.OutcomeCount limited = new AnalyticsService.OutcomeCount();
        limited.setId("RATE_LIMITED");
        limited.setCount(1);
        mongoTemplate.outcomeResults = List.of(ok, limited);

        AnalyticsSummaryResponse summary = analyticsService.getSummary(5L, "orders", null, null);
        assertEquals(10L, summary.getTotalRequests());
        assertEquals(7L, summary.getSuccessCount());
        assertEquals(2L, summary.getClientErrorCount());
        assertEquals(1L, summary.getServerErrorCount());
        assertEquals(1L, summary.getRateLimitedCount());
        assertEquals(2L, summary.getIdempotencyReplayedCount());
        assertEquals(14.57, summary.getAvgDurationMs());
        assertEquals(80L, summary.getMaxDurationMs());
        assertEquals(7L, summary.getOutcomeBreakdown().get("SUCCESS"));
        assertEquals(1L, summary.getOutcomeBreakdown().get("RATE_LIMITED"));
    }

    @Test
    void routeBreakdownMapsPerRouteMetrics() {
        AnalyticsService.RouteAggregate routeAgg = new AnalyticsService.RouteAggregate();
        routeAgg.setOrganizationId(5L);
        routeAgg.setRouteId("orders-create");
        routeAgg.setTotalRequests(4);
        routeAgg.setSuccessCount(3);
        routeAgg.setClientErrorCount(1);
        routeAgg.setServerErrorCount(0);
        routeAgg.setRateLimitedCount(1);
        routeAgg.setIdempotencyReplayedCount(1);
        routeAgg.setAvgDurationMs(22.345);
        routeAgg.setMaxDurationMs(55);
        mongoTemplate.routeResults = List.of(routeAgg);

        List<RouteAnalyticsResponse> breakdown = analyticsService.getRouteBreakdown(5L, null, null);
        assertEquals(1, breakdown.size());
        assertEquals("orders-create", breakdown.get(0).getRouteId());
        assertEquals(22.35, breakdown.get(0).getAvgDurationMs());
    }

    @Test
    void eventsClampsPageSizeAndComputesPagination() {
        AccessEventDocument doc = new AccessEventDocument();
        doc.setId("evt-1");
        doc.setOrganizationId(5L);
        doc.setRouteId("orders-get");
        doc.setStatusCode(200);
        doc.setOutcome("SUCCESS");
        doc.setOccurredAt(LocalDateTime.of(2026, 12, 2, 14, 0));

        mongoTemplate.totalCount = 105;
        mongoTemplate.foundDocs = List.of(doc);

        PagedAccessEventsResponse paged = analyticsService.getEvents(5L, null, null, null, null, null, -2, 500);
        assertEquals(0, paged.getPage());
        assertEquals(100, paged.getSize());
        assertEquals(105L, paged.getTotalElements());
        assertEquals(2, paged.getTotalPages());
        assertEquals(1, paged.getContent().size());
        assertEquals("evt-1", paged.getContent().get(0).getEventId());
    }

    static class StubMongoTemplate extends MongoTemplate {
        List<AnalyticsService.SummaryAggregate> summaryResults = List.of();
        List<AnalyticsService.RouteAggregate> routeResults = List.of();
        List<AnalyticsService.OutcomeCount> outcomeResults = List.of();
        List<AccessEventDocument> foundDocs = List.of();
        long totalCount = 0L;

        StubMongoTemplate() {
            super(dummyFactory(), new MappingMongoConverter(NoOpDbRefResolver.INSTANCE, new MongoMappingContext()));
        }

        private static MongoDatabaseFactory dummyFactory() {
            return (MongoDatabaseFactory) Proxy.newProxyInstance(
                    MongoDatabaseFactory.class.getClassLoader(),
                    new Class<?>[]{MongoDatabaseFactory.class},
                    (proxy, method, args) -> null);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <O> AggregationResults<O> aggregate(Aggregation aggregation, Class<?> inputType, Class<O> outputType) {
            List<O> list;
            if (outputType == AnalyticsService.SummaryAggregate.class) {
                list = (List<O>) summaryResults;
            } else if (outputType == AnalyticsService.RouteAggregate.class) {
                list = (List<O>) routeResults;
            } else if (outputType == AnalyticsService.OutcomeCount.class) {
                list = (List<O>) outcomeResults;
            } else {
                list = List.of();
            }
            return new AggregationResults<>(list, new Document());
        }

        @Override
        public long count(Query query, Class<?> entityClass) {
            return totalCount;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> List<T> find(Query query, Class<T> entityClass) {
            return (List<T>) foundDocs;
        }
    }
}
