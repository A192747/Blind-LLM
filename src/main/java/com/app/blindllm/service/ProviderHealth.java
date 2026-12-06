package com.app.blindllm.service;

import java.time.Instant;
import java.util.List;

/**
 * Last known result of the provider credential/model check.
 */
public record ProviderHealth(
        String status,
        String baseUrl,
        boolean credentialsConfigured,
        Integer httpStatus,
        long latencyMs,
        Instant checkedAt,
        List<String> models,
        String error
) {

    public static ProviderHealth unknown(String baseUrl, boolean credentialsConfigured) {
        return new ProviderHealth(
                "UNKNOWN",
                baseUrl,
                credentialsConfigured,
                null,
                0L,
                null,
                List.of(),
                null
        );
    }
}
