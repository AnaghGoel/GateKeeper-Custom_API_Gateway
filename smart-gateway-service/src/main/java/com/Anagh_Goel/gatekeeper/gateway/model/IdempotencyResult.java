package com.Anagh_Goel.gatekeeper.gateway.model;

import lombok.AllArgsConstructor;
import lombok.Getter;
import org.springframework.http.ResponseEntity;

@Getter
@AllArgsConstructor
public class IdempotencyResult {

    private final boolean replayed;
    private final String key;
    private final String requestHash;
    private final ResponseEntity<byte[]> cachedResponse;

    public static IdempotencyResult acquired(String key, String requestHash) {
        return new IdempotencyResult(false, key, requestHash, null);
    }

    public static IdempotencyResult replayed(String key, String requestHash, ResponseEntity<byte[]> cachedResponse) {
        return new IdempotencyResult(true, key, requestHash, cachedResponse);
    }
}
