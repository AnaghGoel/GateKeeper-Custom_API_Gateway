package com.Anagh_Goel.gatekeeper.gateway.service;

import com.Anagh_Goel.gatekeeper.gateway.dto.GatewayErrorResponse;
import com.Anagh_Goel.gatekeeper.gateway.dto.GatewayRoute;
import com.Anagh_Goel.gatekeeper.gateway.dto.HeaderRule;
import com.Anagh_Goel.gatekeeper.gateway.event.AccessEventPublisher;
import com.Anagh_Goel.gatekeeper.gateway.event.GatewayAccessEvent;
import com.Anagh_Goel.gatekeeper.gateway.exception.GatewayPolicyException;
import com.Anagh_Goel.gatekeeper.gateway.model.CompiledRoute;
import com.Anagh_Goel.gatekeeper.gateway.model.IdempotencyResult;
import com.Anagh_Goel.gatekeeper.gateway.model.RateLimitResult;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class GatewayService {

    private static final Set<String> REQUEST_HOP_BY_HOP_HEADERS = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailers", "transfer-encoding", "upgrade", "host", "content-length",
            "expect", "http2-settings"
    );

    private static final Set<String> RESPONSE_HOP_BY_HOP_HEADERS = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailers", "transfer-encoding", "upgrade", "content-length"
    );

    private final RouteRegistry routeRegistry;
    private final ObjectMapper objectMapper;
    private final RateLimitService rateLimitService;
    private final IdempotencyService idempotencyService;
    private final AccessEventPublisher accessEventPublisher;
    private final HttpClient httpClient;

    @Autowired
    public GatewayService(RouteRegistry routeRegistry,
                          ObjectMapper objectMapper,
                          RateLimitService rateLimitService,
                          IdempotencyService idempotencyService,
                          AccessEventPublisher accessEventPublisher) {
        this(routeRegistry, objectMapper, rateLimitService, idempotencyService, accessEventPublisher,
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build());
    }

    GatewayService(RouteRegistry routeRegistry,
                   ObjectMapper objectMapper,
                   RateLimitService rateLimitService,
                   IdempotencyService idempotencyService,
                   AccessEventPublisher accessEventPublisher,
                   HttpClient httpClient) {
        this.routeRegistry = routeRegistry;
        this.objectMapper = objectMapper;
        this.rateLimitService = rateLimitService;
        this.idempotencyService = idempotencyService;
        this.accessEventPublisher = accessEventPublisher;
        this.httpClient = httpClient;
    }

    public ResponseEntity<byte[]> handle(HttpServletRequest request) {
        long startedAt = System.nanoTime();

        String outcome = "TARGET_ERROR";
        int statusCode = HttpStatus.INTERNAL_SERVER_ERROR.value();
        boolean rateLimited = false;
        boolean idempotencyReplayed = false;
        Long organizationId = null;
        String routeId = null;
        String targetUrl = null;
        HttpHeaders policyHeaders = new HttpHeaders();

        String correlationId = correlationId(request);
        String clientIp = clientIp(request);

        try {
            Optional<CompiledRoute> matchedRoute = routeRegistry.find(request.getRequestURI());

            if (matchedRoute.isEmpty()) {
                outcome = "ROUTE_NOT_FOUND";
                statusCode = HttpStatus.NOT_FOUND.value();
                return error(HttpStatus.NOT_FOUND, "No active route matches this request",
                        correlationId, null);
            }

            CompiledRoute compiledRoute = matchedRoute.get();
            GatewayRoute route = compiledRoute.getGatewayRoute();
            organizationId = route.getOrganizationId();
            routeId = route.getRouteId();

            String method = request.getMethod().toUpperCase(Locale.ENGLISH);
            if (!route.getAllowedMethods().contains(method)) {
                outcome = "METHOD_NOT_ALLOWED";
                statusCode = HttpStatus.METHOD_NOT_ALLOWED.value();

                HttpHeaders headers = new HttpHeaders();
                headers.set(HttpHeaders.ALLOW, String.join(", ", route.getAllowedMethods()));
                return error(HttpStatus.METHOD_NOT_ALLOWED, "HTTP method is not allowed for this route",
                        correlationId, headers);
            }

            RateLimitResult rateLimit = rateLimitService.check(route, clientIp);
            policyHeaders = rateLimitHeaders(rateLimit);

            if (!rateLimit.isAllowed()) {
                rateLimited = true;
                outcome = "RATE_LIMITED";
                statusCode = HttpStatus.TOO_MANY_REQUESTS.value();

                policyHeaders.set(HttpHeaders.RETRY_AFTER,
                        String.valueOf(rateLimit.getRetryAfterSeconds()));
                return error(HttpStatus.TOO_MANY_REQUESTS, "Rate limit exceeded",
                        correlationId, policyHeaders);
            }

            byte[] requestBody = readRequestBody(request);

            IdempotencyResult idempotencyResult = null;
            if (route.isIdempotencyEnabled() && HttpMethod.POST.matches(method)) {
                String idempotencyKey = request.getHeader(IdempotencyService.IDEMPOTENCY_KEY_HEADER);
                String requestHash = idempotencyService.computeRequestHash(
                        method, request.getRequestURI(), request.getQueryString(), requestBody);
                idempotencyResult = idempotencyService.acquireOrReplay(route, idempotencyKey, requestHash);

                if (idempotencyResult.isReplayed()) {
                    idempotencyReplayed = true;
                    outcome = "IDEMPOTENT_REPLAY";
                    ResponseEntity<byte[]> cached = idempotencyResult.getCachedResponse();
                    statusCode = cached.getStatusCode().value();

                    HttpHeaders mergedHeaders = new HttpHeaders();
                    mergedHeaders.putAll(cached.getHeaders());
                    mergedHeaders.putAll(policyHeaders);
                    mergedHeaders.set("X-Correlation-ID", correlationId);
                    return ResponseEntity.status(cached.getStatusCode())
                            .headers(mergedHeaders)
                            .body(cached.getBody());
                }
            }

            targetUrl = buildTargetUri(compiledRoute, request).toString();
            HttpRequest outboundRequest = buildOutboundRequest(
                    request, route, URI.create(targetUrl), method, requestBody, correlationId);

            HttpResponse<byte[]> downstreamResponse;
            try {
                downstreamResponse = httpClient.send(outboundRequest, HttpResponse.BodyHandlers.ofByteArray());
            } catch (HttpTimeoutException exception) {
                releaseIdempotencyLock(idempotencyResult);
                outcome = "TARGET_TIMEOUT";
                statusCode = HttpStatus.GATEWAY_TIMEOUT.value();
                return error(HttpStatus.GATEWAY_TIMEOUT, "Upstream service timed out",
                        correlationId, policyHeaders);
            } catch (IOException exception) {
                releaseIdempotencyLock(idempotencyResult);
                outcome = "TARGET_ERROR";
                statusCode = HttpStatus.BAD_GATEWAY.value();
                return error(HttpStatus.BAD_GATEWAY, "Upstream service is unreachable",
                        correlationId, policyHeaders);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                releaseIdempotencyLock(idempotencyResult);
                outcome = "TARGET_ERROR";
                statusCode = HttpStatus.BAD_GATEWAY.value();
                return error(HttpStatus.BAD_GATEWAY, "Upstream request was interrupted",
                        correlationId, policyHeaders);
            }

            statusCode = downstreamResponse.statusCode();
            HttpHeaders responseHeaders = buildDownstreamResponseHeaders(downstreamResponse, route);
            byte[] responseBody = downstreamResponse.body() == null ? new byte[0] : downstreamResponse.body();

            if (idempotencyResult != null) {
                if (statusCode < 500) {
                    idempotencyService.complete(
                            idempotencyResult.getKey(),
                            idempotencyResult.getRequestHash(),
                            statusCode,
                            responseHeaders,
                            responseBody);
                } else {
                    idempotencyService.release(idempotencyResult.getKey());
                }
            }

            outcome = statusCode < 400 ? "SUCCESS" : "UPSTREAM_ERROR";

            HttpHeaders finalHeaders = new HttpHeaders();
            finalHeaders.putAll(responseHeaders);
            finalHeaders.putAll(policyHeaders);
            finalHeaders.set("X-Correlation-ID", correlationId);

            return ResponseEntity.status(statusCode)
                    .headers(finalHeaders)
                    .body(responseBody);
        } catch (GatewayPolicyException exception) {
            outcome = exception.getOutcome();
            statusCode = exception.getStatus().value();
            return error(exception.getStatus(), exception.getMessage(), correlationId, policyHeaders);
        } finally {
            long durationMs = (System.nanoTime() - startedAt) / 1_000_000;
            accessEventPublisher.publish(new GatewayAccessEvent(
                    UUID.randomUUID().toString(),
                    correlationId,
                    organizationId,
                    routeId,
                    request.getMethod(),
                    request.getRequestURI(),
                    targetUrl,
                    statusCode,
                    outcome,
                    rateLimited,
                    idempotencyReplayed,
                    durationMs,
                    clientIp,
                    LocalDateTime.now()
            ));
        }
    }

    URI buildTargetUri(CompiledRoute compiledRoute, HttpServletRequest request) {
        GatewayRoute route = compiledRoute.getGatewayRoute();
        String base = stripTrailingSlash(route.getTargetBaseUrl());
        String targetPrefix = normalizeTargetPrefix(route.getTargetPathPrefix());
        String remainder = extractRemainder(compiledRoute, request.getRequestURI());

        String combinedPath;
        if ("/".equals(targetPrefix)) {
            combinedPath = remainder.isEmpty() ? "/" : remainder;
        } else {
            combinedPath = targetPrefix + remainder;
        }

        StringBuilder uri = new StringBuilder(base).append(combinedPath);
        String query = request.getQueryString();
        if (query != null && !query.isEmpty()) {
            uri.append('?').append(query);
        }
        return URI.create(uri.toString());
    }

    private HttpRequest buildOutboundRequest(HttpServletRequest request,
                                             GatewayRoute route,
                                             URI targetUri,
                                             String method,
                                             byte[] requestBody,
                                             String correlationId) {
        HttpHeaders outboundHeaders = new HttpHeaders();
        Enumeration<String> headerNames = request.getHeaderNames();
        if (headerNames != null) {
            while (headerNames.hasMoreElements()) {
                String name = headerNames.nextElement();
                if (!REQUEST_HOP_BY_HOP_HEADERS.contains(name.toLowerCase(Locale.ENGLISH))) {
                    List<String> values = Collections.list(request.getHeaders(name));
                    outboundHeaders.put(name, values);
                }
            }
        }

        applyHeaderRules(outboundHeaders, route.getHeaderRules(), "REQUEST");
        outboundHeaders.set("X-Correlation-ID", correlationId);

        int timeoutMs = route.getResponseTimeoutMs() == null ? 5000 : Math.max(route.getResponseTimeoutMs(), 1);
        HttpRequest.BodyPublisher bodyPublisher = requestBody.length > 0
                ? HttpRequest.BodyPublishers.ofByteArray(requestBody)
                : HttpRequest.BodyPublishers.noBody();

        HttpRequest.Builder builder = HttpRequest.newBuilder(targetUri)
                .timeout(Duration.ofMillis(timeoutMs))
                .method(method, bodyPublisher);

        outboundHeaders.forEach((name, values) -> {
            if (!REQUEST_HOP_BY_HOP_HEADERS.contains(name.toLowerCase(Locale.ENGLISH))) {
                for (String value : values) {
                    builder.header(name, value);
                }
            }
        });

        return builder.build();
    }

    private HttpHeaders buildDownstreamResponseHeaders(HttpResponse<byte[]> downstreamResponse, GatewayRoute route) {
        HttpHeaders responseHeaders = new HttpHeaders();
        downstreamResponse.headers().map().forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ENGLISH);
            if (!lower.startsWith(":") && !RESPONSE_HOP_BY_HOP_HEADERS.contains(lower)) {
                responseHeaders.put(name, values);
            }
        });
        applyHeaderRules(responseHeaders, route.getHeaderRules(), "RESPONSE");
        return responseHeaders;
    }

    private void applyHeaderRules(HttpHeaders headers, List<HeaderRule> rules, String direction) {
        if (rules == null || rules.isEmpty()) {
            return;
        }
        for (HeaderRule rule : rules) {
            if (direction.equalsIgnoreCase(rule.getDirection())
                    && "REMOVE".equalsIgnoreCase(rule.getAction())) {
                headers.remove(rule.getHeaderName());
            }
        }
        for (HeaderRule rule : rules) {
            if (direction.equalsIgnoreCase(rule.getDirection())
                    && "ADD".equalsIgnoreCase(rule.getAction())
                    && rule.getHeaderValue() != null) {
                headers.set(rule.getHeaderName(), rule.getHeaderValue());
            }
        }
    }

    private byte[] readRequestBody(HttpServletRequest request) {
        try {
            return request.getInputStream().readAllBytes();
        } catch (IOException exception) {
            throw new GatewayPolicyException(
                    HttpStatus.BAD_REQUEST,
                    "Unable to read request body",
                    "INVALID_REQUEST_BODY");
        }
    }

    private void releaseIdempotencyLock(IdempotencyResult result) {
        if (result != null && !result.isReplayed()) {
            idempotencyService.release(result.getKey());
        }
    }

    private String extractRemainder(CompiledRoute compiledRoute, String requestUri) {
        String sourcePrefix = compiledRoute.getSourcePathPrefix();
        if (!sourcePrefix.contains("*") && !sourcePrefix.contains("{") && requestUri.startsWith(sourcePrefix)) {
            return requestUri.substring(sourcePrefix.length());
        }
        String extracted = compiledRoute.getPathPattern()
                .extractPathWithinPattern(PathContainer.parsePath(requestUri))
                .value();
        if (extracted.isEmpty()) {
            return "";
        }
        return extracted.startsWith("/") ? extracted : "/" + extracted;
    }

    private String stripTrailingSlash(String url) {
        String trimmed = url.trim();
        while (trimmed.endsWith("/") && trimmed.length() > 1) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private String normalizeTargetPrefix(String prefix) {
        if (prefix == null || prefix.trim().isEmpty()) {
            return "/";
        }
        String normalized = prefix.trim();
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        return stripTrailingSlash(normalized);
    }

    private String correlationId(HttpServletRequest request) {
        String correlationId = request.getHeader("X-Correlation-ID");

        if (correlationId == null || correlationId.trim().isEmpty()) {
            return UUID.randomUUID().toString();
        }
        return correlationId;
    }

    private String clientIp(HttpServletRequest request) {
        String remoteAddr = request.getRemoteAddr();
        return remoteAddr == null ? "unknown" : remoteAddr;
    }

    private HttpHeaders rateLimitHeaders(RateLimitResult result) {
        HttpHeaders headers = new HttpHeaders();
        if (result.getLimit() > 0) {
            headers.set("X-RateLimit-Limit", String.valueOf(result.getLimit()));
            headers.set("X-RateLimit-Remaining", String.valueOf(result.getRemaining()));
        }
        return headers;
    }

    private ResponseEntity<byte[]> error(HttpStatus status,
                                         String message,
                                         String correlationId,
                                         HttpHeaders additionalHeaders) {

        GatewayErrorResponse response = new GatewayErrorResponse(status.value(), message,
                correlationId, LocalDateTime.now());

        HttpHeaders headers = new HttpHeaders();
        if (additionalHeaders != null) {
            headers.putAll(additionalHeaders);
        }

        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Correlation-ID", correlationId);

        return ResponseEntity.status(status).headers(headers)
                .body(objectMapper.writeValueAsString(response).getBytes(StandardCharsets.UTF_8));
    }
}
