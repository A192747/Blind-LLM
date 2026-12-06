package com.app.blindllm.service;

import com.app.blindllm.config.AnonymizerProperties;
import com.app.blindllm.service.UpstreamClient.UpstreamResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Checks the configured provider credentials at startup and exposes the result
 * (health + available models) through the API.
 */
@Service
public class ProviderHealthService {

    private static final Logger log = LoggerFactory.getLogger(ProviderHealthService.class);
    private static final int MAX_ERROR_LENGTH = 300;

    private final UpstreamClient upstreamClient;
    private final AnonymizerProperties properties;
    private final JsonMapper jsonMapper;

    private volatile ProviderHealth current;

    public ProviderHealthService(UpstreamClient upstreamClient,
                                 AnonymizerProperties properties,
                                 JsonMapper jsonMapper) {
        this.upstreamClient = upstreamClient;
        this.properties = properties;
        this.jsonMapper = jsonMapper;
        this.current = ProviderHealth.unknown(baseUrl(), credentialsConfigured());
    }

    @EventListener(ApplicationReadyEvent.class)
    public void checkOnStartup() {
        if (!properties.getStartupCheck().isEnabled()) {
            log.info("Provider startup check is disabled (anonymizer.startup-check.enabled=false)");
            return;
        }
        if (!credentialsConfigured()) {
            log.warn("No upstream API key is configured. The startup check will use an unauthenticated "
                    + "request; set UPSTREAM_API_KEY or pass Authorization on each client request.");
        }
        refresh();
    }

    /**
     * Calls the provider's /models endpoint and updates the cached health state.
     */
    public synchronized ProviderHealth refresh() {
        String baseUrl = baseUrl();
        boolean credentialsConfigured = credentialsConfigured();
        long startedAt = System.nanoTime();

        try {
            UpstreamResponse response = upstreamClient.models(null, properties.getStartupCheck().getTimeout());
            long latencyMs = elapsedMillis(startedAt);

            if (!response.status().is2xxSuccessful()) {
                String error = "HTTP " + response.status().value();
                String providerMessage = providerMessage(response.body());
                if (StringUtils.hasText(providerMessage)) {
                    error = error + ": " + providerMessage;
                }
                current = new ProviderHealth(
                        "DOWN",
                        baseUrl,
                        credentialsConfigured,
                        response.status().value(),
                        latencyMs,
                        Instant.now(),
                        List.of(),
                        Map.of(),
                        error
                );
                log.warn("Provider health: DOWN (HTTP {}, {} ms) — {}",
                        response.status().value(), latencyMs, error);
                if (!credentialsConfigured) {
                    log.warn("Provider rejected the unauthenticated request. Configure UPSTREAM_API_KEY "
                            + "or send an Authorization header with each request.");
                }
                return current;
            }

            List<String> models = parseModels(response.body());
            Map<String, ProviderHealth.ModelLimits> modelLimits =
                    upstreamClient.geminiModelLimits(properties.getStartupCheck().getTimeout());
            current = new ProviderHealth(
                    "UP",
                    baseUrl,
                    credentialsConfigured,
                    response.status().value(),
                    latencyMs,
                    Instant.now(),
                    models,
                    modelLimits,
                    null
            );
            log.info("Provider health: UP (HTTP {}, {} ms, {} model(s), {} model limit(s))",
                    response.status().value(), latencyMs, models.size(), modelLimits.size());
            if (models.isEmpty()) {
                log.warn("Provider returned an empty model list from /models");
            } else {
                log.info("Available models: {}", String.join(", ", models));
            }
            return current;

        } catch (RuntimeException e) {
            long latencyMs = elapsedMillis(startedAt);
            String error = describeException(e);
            current = new ProviderHealth(
                    "DOWN",
                    baseUrl,
                    credentialsConfigured,
                    null,
                    latencyMs,
                    Instant.now(),
                    List.of(),
                    Map.of(),
                    truncate(error)
            );
            log.error("Provider health: DOWN ({} ms) — {}", latencyMs, truncate(error));
            return current;
        }
    }

    public ProviderHealth current() {
        return current;
    }

    private List<String> parseModels(String body) {
        JsonNode root = jsonMapper.readTree(body);
        JsonNode data = root.path("data");
        if (!data.isArray()) {
            throw new IllegalStateException("Provider /models response does not contain a data array");
        }

        List<String> models = new ArrayList<>();
        for (JsonNode item : data) {
            String id = item.path("id").asString("");
            if (StringUtils.hasText(id)) {
                models.add(id);
            }
        }
        models.sort(Comparator.naturalOrder());
        return models.stream().distinct().toList();
    }

    private String providerMessage(String body) {
        if (!StringUtils.hasText(body)) {
            return null;
        }
        try {
            JsonNode root = jsonMapper.readTree(body);
            String message = root.path("error").path("message").asString("");
            if (StringUtils.hasText(message)) {
                return truncate(message);
            }
        } catch (RuntimeException ignored) {
            // Fall through and use the raw body for diagnostics.
        }
        return truncate(body);
    }

    private String baseUrl() {
        return properties.getUpstream().getBaseUrl();
    }

    private boolean credentialsConfigured() {
        return StringUtils.hasText(properties.getUpstream().getApiKey());
    }

    private static long elapsedMillis(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000L;
    }

    private static String describeException(Throwable throwable) {
        StringBuilder description = new StringBuilder(throwable.getClass().getSimpleName());
        String message = throwable.getMessage();
        if (StringUtils.hasText(message)) {
            description.append(": ").append(message);
        }
        Throwable cause = throwable.getCause();
        if (cause != null && cause != throwable) {
            String causeMessage = cause.getMessage();
            if (StringUtils.hasText(causeMessage) && !description.toString().contains(causeMessage)) {
                description.append(" (").append(cause.getClass().getSimpleName())
                        .append(": ").append(causeMessage).append(')');
            }
        }
        return truncate(description.toString());
    }

    private static String truncate(String value) {
        String normalized = value.replaceAll("\\s+", " ").trim();
        if (normalized.length() <= MAX_ERROR_LENGTH) {
            return normalized;
        }
        return normalized.substring(0, MAX_ERROR_LENGTH) + "...";
    }
}
