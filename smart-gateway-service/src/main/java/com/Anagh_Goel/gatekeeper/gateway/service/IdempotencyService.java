package com.Anagh_Goel.gatekeeper.gateway.service;

import com.Anagh_Goel.gatekeeper.gateway.dto.GatewayRoute;
import com.Anagh_Goel.gatekeeper.gateway.exception.GatewayPolicyException;
import com.Anagh_Goel.gatekeeper.gateway.model.IdempotencyResult;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Redis-backed idempotency handler for POST requests on idempotent routes.
 */
@Service
public class IdempotencyService {

    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    public static final String REPLAYED_HEADER = "X-Idempotent-Replayed";

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);
    private static final String STATE_IN_PROGRESS = "IN_PROGRESS";
    private static final String STATE_COMPLETED = "COMPLETED";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Duration responseTtl;

    public IdempotencyService(StringRedisTemplate redisTemplate,
                              ObjectMapper objectMapper,
                              @Value("${gateway.idempotency.ttl-seconds:86400}") long ttlSeconds) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.responseTtl = Duration.ofSeconds(Math.max(ttlSeconds, 1));
    }

    /**
     * Acquires an in-progress idempotency lock or returns a previously completed response.
     */
    public IdempotencyResult acquireOrReplay(GatewayRoute route,
                                             String idempotencyKey,
                                             String requestHash) {
        if (idempotencyKey == null || idempotencyKey.trim().isEmpty()) {
            throw new GatewayPolicyException(
                    HttpStatus.BAD_REQUEST,
                    "Idempotency-Key header is required for this route",
                    "IDEMPOTENCY_KEY_MISSING");
        }

        String redisKey = buildRedisKey(route, idempotencyKey.trim());
        Duration lockTtl = inProgressTtl(route);

        try {
            IdempotencyRecord inProgress = new IdempotencyRecord(
                    STATE_IN_PROGRESS, requestHash, 0, null, null);
            String serializedLock = objectMapper.writeValueAsString(inProgress);

            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(redisKey, serializedLock, lockTtl);
            if (Boolean.TRUE.equals(acquired)) {
                return IdempotencyResult.acquired(redisKey, requestHash);
            }

            String existingJson = redisTemplate.opsForValue().get(redisKey);
            if (existingJson == null) {
                // Key expired or was released between setIfAbsent and get; retry lock once.
                Boolean retried = redisTemplate.opsForValue().setIfAbsent(redisKey, serializedLock, lockTtl);
                if (Boolean.TRUE.equals(retried)) {
                    return IdempotencyResult.acquired(redisKey, requestHash);
                }
                throw conflict("A request with this Idempotency-Key is already in progress", "IDEMPOTENCY_CONFLICT");
            }

            IdempotencyRecord existing = objectMapper.readValue(existingJson, IdempotencyRecord.class);
            if (!requestHash.equals(existing.getRequestHash())) {
                throw conflict("Idempotency-Key was already used with a different request", "IDEMPOTENCY_KEY_REUSED");
            }

            if (STATE_IN_PROGRESS.equals(existing.getState())) {
                throw conflict("A request with this Idempotency-Key is already in progress", "IDEMPOTENCY_CONFLICT");
            }

            return IdempotencyResult.replayed(redisKey, requestHash, buildCachedResponse(existing));
        } catch (GatewayPolicyException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new GatewayPolicyException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Idempotency service is temporarily unavailable",
                    "POLICY_UNAVAILABLE");
        }
    }

    /**
     * Persists a completed downstream response so future retries replay identically.
     */
    public void complete(String redisKey,
                         String requestHash,
                         int statusCode,
                         HttpHeaders responseHeaders,
                         byte[] body) {
        try {
            Map<String, List<String>> headerMap = new LinkedHashMap<>();
            if (responseHeaders != null) {
                responseHeaders.forEach((name, values) -> headerMap.put(name, List.copyOf(values)));
            }
            String bodyBase64 = body == null ? null : Base64.getEncoder().encodeToString(body);
            IdempotencyRecord completed = new IdempotencyRecord(
                    STATE_COMPLETED, requestHash, statusCode, headerMap, bodyBase64);
            redisTemplate.opsForValue().set(redisKey, objectMapper.writeValueAsString(completed), responseTtl);
        } catch (Exception exception) {
            log.warn("Failed to persist idempotent response for key {}", redisKey, exception);
        }
    }

    /**
     * Releases an in-progress lock after a transient failure so the client can safely retry.
     */
    public void release(String redisKey) {
        try {
            redisTemplate.delete(redisKey);
        } catch (Exception exception) {
            log.warn("Failed to release idempotency lock for key {}", redisKey, exception);
        }
    }

    /**
     * Computes a deterministic SHA-256 fingerprint for method, URI path/query, and request body.
     */
    public String computeRequestHash(String method, String path, String queryString, byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(method.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) '\n');
            digest.update(path.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) '\n');
            if (queryString != null) {
                digest.update(queryString.getBytes(StandardCharsets.UTF_8));
            }
            digest.update((byte) '\n');
            if (body != null) {
                digest.update(body);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable", exception);
        }
    }

    private String buildRedisKey(GatewayRoute route, String idempotencyKey) {
        return "gateway:idempotency:" + route.getOrganizationId() + ":" + route.getRouteId() + ":" + idempotencyKey;
    }

    private Duration inProgressTtl(GatewayRoute route) {
        long timeoutSeconds = route.getResponseTimeoutMs() == null
                ? 30L
                : Math.max(1L, (route.getResponseTimeoutMs() + 999L) / 1000L);
        return Duration.ofSeconds(Math.max(timeoutSeconds + 30L, 60L));
    }

    private ResponseEntity<byte[]> buildCachedResponse(IdempotencyRecord record) {
        HttpHeaders headers = new HttpHeaders();
        if (record.getHeaders() != null) {
            record.getHeaders().forEach((name, values) -> headers.put(name, List.copyOf(values)));
        }
        headers.set(REPLAYED_HEADER, "true");
        byte[] body = record.getBodyBase64() == null
                ? new byte[0]
                : Base64.getDecoder().decode(record.getBodyBase64());
        return ResponseEntity.status(record.getStatusCode()).headers(headers).body(body);
    }

    private GatewayPolicyException conflict(String message, String outcome) {
        return new GatewayPolicyException(HttpStatus.CONFLICT, message, outcome);
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    static class IdempotencyRecord {
        private String state;
        private String requestHash;
        private int statusCode;
        private Map<String, List<String>> headers;
        private String bodyBase64;
    }
}
