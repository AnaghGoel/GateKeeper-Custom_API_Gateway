package com.Anagh_Goel.gatekeeper.analytics.document;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDateTime;

@Getter
@Setter
@NoArgsConstructor
@Document(collection = "access_events")
@CompoundIndexes({
        @CompoundIndex(name = "org_occurred_idx", def = "{'organizationId': 1, 'occurredAt': -1}"),
        @CompoundIndex(name = "org_route_occurred_idx", def = "{'organizationId': 1, 'routeId': 1, 'occurredAt': -1}")
})
public class AccessEventDocument {

    @Id
    private String id;

    private String correlationId;

    @Indexed
    private Long organizationId;

    @Indexed
    private String routeId;

    private String httpMethod;
    private String requestPath;
    private String targetUrl;
    private int statusCode;

    @Indexed
    private String outcome;

    private boolean rateLimited;
    private boolean idempotencyReplayed;
    private long durationMs;
    private String clientIp;

    @Indexed
    private LocalDateTime occurredAt;
}
