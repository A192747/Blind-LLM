package com.app.blindllm.service;

import java.time.Instant;
import java.util.List;
import java.util.Map;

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
        Map<String, ModelLimits> modelLimits,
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
                Map.of(),
                null
        );
    }

    /**
     * Token limits advertised by the upstream provider for one model. Keys in
     * {@link ProviderHealth#modelLimits()} are model ids without the optional
     * {@code models/} prefix.
     */
    public record ModelLimits(long contextLength, long maxOutputTokens) {
    }
}
