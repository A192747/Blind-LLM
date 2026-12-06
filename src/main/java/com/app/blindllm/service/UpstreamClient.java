package com.app.blindllm.service;

import com.app.blindllm.config.AnonymizerProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class UpstreamClient {

    private static final Logger log = LoggerFactory.getLogger(UpstreamClient.class);

    private final RestClient.Builder restClientBuilder;
    private final AnonymizerProperties properties;
    private final JsonMapper jsonMapper;

    public UpstreamClient(RestClient.Builder restClientBuilder,
                          AnonymizerProperties properties,
                          JsonMapper jsonMapper) {
        this.restClientBuilder = restClientBuilder;
        this.properties = properties;
        this.jsonMapper = jsonMapper;
    }

    public UpstreamResponse chatCompletions(String clientAuthorization, JsonNode requestBody) {
        String json = jsonMapper.writeValueAsString(requestBody);
        String url = endpoint("/chat/completions");
        long startedAt = System.nanoTime();

        UpstreamResponse response = client(null)
                .post()
                .uri(url)
                .headers(headers -> applyAuthorization(headers, clientAuthorization))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .body(json)
                .exchange((request, upstreamResponse) -> new UpstreamResponse(
                        upstreamResponse.getStatusCode(),
                        new String(upstreamResponse.getBody().readAllBytes(), StandardCharsets.UTF_8),
                        upstreamResponse.getHeaders().getContentType()
                ));

        log.debug("Upstream POST {} -> HTTP {} ({} ms)",
                url, response.status().value(), elapsedMillis(startedAt));
        return response;
    }

    public UpstreamResponse models(String clientAuthorization) {
        return models(clientAuthorization, null);
    }

    /**
     * Same as {@link #models(String)}, but with connect/read timeout override.
     * Used by the startup check so an unreachable provider cannot stall startup.
     */
    public UpstreamResponse models(String clientAuthorization, Duration timeout) {
        String url = endpoint("/models");
        long startedAt = System.nanoTime();

        UpstreamResponse response = client(timeout)
                .get()
                .uri(url)
                .headers(headers -> applyAuthorization(headers, clientAuthorization))
                .accept(MediaType.APPLICATION_JSON)
                .exchange((request, upstreamResponse) -> new UpstreamResponse(
                        upstreamResponse.getStatusCode(),
                        new String(upstreamResponse.getBody().readAllBytes(), StandardCharsets.UTF_8),
                        upstreamResponse.getHeaders().getContentType()
                ));

        log.debug("Upstream GET {} -> HTTP {} ({} ms)",
                url, response.status().value(), elapsedMillis(startedAt));
        return response;
    }

    /**
     * Fetches per-model token limits from Gemini's native models endpoint when the
     * configured upstream is Gemini's OpenAI-compatible endpoint.
     *
     * <p>The OpenAI-compatible {@code /models} response does not contain context
     * limits, but OpenCode/OpenChamber needs them to decide when to auto-compact.
     * Returning the real values avoids both premature compaction and invalid
     * requests above the model window. Any failure yields an empty map so a
     * metadata lookup can never break health checks or chat requests.</p>
     */
    public Map<String, ProviderHealth.ModelLimits> geminiModelLimits(Duration timeout) {
        String url = geminiNativeModelsUrl();
        if (url == null) {
            return Map.of();
        }

        long startedAt = System.nanoTime();
        try {
            String apiKey = configuredApiKey();
            UpstreamResponse response = apiKey == null
                    ? null
                    : nativeGet(url, timeout, headers -> headers.set("x-goog-api-key", apiKey));
            if (response == null || response.status().value() == 401 || response.status().value() == 403) {
                // OAuth access tokens are accepted as Bearer while API keys use x-goog-api-key.
                response = nativeGet(url, timeout, headers -> applyAuthorization(headers, null));
            }

            log.debug("Upstream GET {} -> HTTP {} ({} ms)",
                    url, response.status().value(), elapsedMillis(startedAt));
            if (!response.status().is2xxSuccessful()) {
                return Map.of();
            }

            JsonNode root = jsonMapper.readTree(response.body());
            JsonNode models = root.path("models");
            if (!models.isArray()) {
                return Map.of();
            }

            Map<String, ProviderHealth.ModelLimits> limits = new LinkedHashMap<>();
            for (JsonNode model : models) {
                String name = model.path("name").asString("");
                long contextLength = model.path("inputTokenLimit").asLong(0L);
                long maxOutputTokens = model.path("outputTokenLimit").asLong(0L);
                if (StringUtils.hasText(name) && contextLength > 0) {
                    limits.put(normalizeModelId(name),
                            new ProviderHealth.ModelLimits(contextLength, maxOutputTokens));
                }
            }
            return limits;
        } catch (RuntimeException e) {
            log.debug("Could not read Gemini model limits from {}: {}", url, e.toString());
            return Map.of();
        }
    }

    private UpstreamResponse nativeGet(String url, Duration timeout,
                                       java.util.function.Consumer<HttpHeaders> headers) {
        return client(timeout)
                .get()
                .uri(url)
                .headers(headers)
                .accept(MediaType.APPLICATION_JSON)
                .exchange((request, upstreamResponse) -> new UpstreamResponse(
                        upstreamResponse.getStatusCode(),
                        new String(upstreamResponse.getBody().readAllBytes(), StandardCharsets.UTF_8),
                        upstreamResponse.getHeaders().getContentType()
                ));
    }

    private String configuredApiKey() {
        String key = properties.getUpstream().getApiKey();
        if (!StringUtils.hasText(key)) {
            return null;
        }
        key = key.trim();
        return key.regionMatches(true, 0, "Bearer ", 0, 7) ? key.substring(7).trim() : key;
    }

    private RestClient client(Duration timeout) {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            return restClientBuilder.build();
        }
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(timeout);
        return restClientBuilder.clone()
                .requestFactory(requestFactory)
                .build();
    }

    private String endpoint(String suffix) {
        return baseUrl() + suffix;
    }

    /**
     * Gemini's OpenAI-compatible base URL ends in {@code /openai}; the native
     * metadata endpoint lives one level up. Other providers return {@code null}.
     */
    private String geminiNativeModelsUrl() {
        String base = baseUrl();
        if (!base.contains("generativelanguage.googleapis.com") || !base.endsWith("/openai")) {
            return null;
        }
        return base.substring(0, base.length() - "/openai".length()) + "/models?pageSize=1000";
    }

    private String baseUrl() {
        String base = properties.getUpstream().getBaseUrl();
        if (!StringUtils.hasText(base)) {
            throw new IllegalStateException("anonymizer.upstream.base-url must not be empty");
        }
        base = base.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }

        // Origin-only URLs get the OpenAI "/v1" prefix. If the configured URL already
        // contains a path (OpenRouter, Gemini, Ollama, vLLM, ...), use it as-is.
        String path = URI.create(base).getPath();
        if (path == null || path.isBlank() || "/".equals(path)) {
            return base + "/v1";
        }
        return base;
    }

    private static String normalizeModelId(String id) {
        return id.startsWith("models/") ? id.substring("models/".length()) : id;
    }

    private static long elapsedMillis(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000L;
    }

    private void applyAuthorization(HttpHeaders headers, String clientAuthorization) {
        String authorization = selectAuthorization(clientAuthorization);
        if (StringUtils.hasText(authorization)) {
            headers.set(HttpHeaders.AUTHORIZATION, authorization);
        }
    }

    private String selectAuthorization(String clientAuthorization) {
        String configuredKey = properties.getUpstream().getApiKey();
        String configuredAuthorization = StringUtils.hasText(configuredKey)
                ? (configuredKey.trim().regionMatches(true, 0, "Bearer ", 0, 7)
                    ? configuredKey.trim()
                    : "Bearer " + configuredKey.trim())
                : null;

        if (properties.getUpstream().isPreferClientAuthorization()
                && StringUtils.hasText(clientAuthorization)) {
            return clientAuthorization;
        }
        if (StringUtils.hasText(configuredAuthorization)) {
            return configuredAuthorization;
        }
        return clientAuthorization;
    }

    public record UpstreamResponse(HttpStatusCode status, String body, MediaType contentType) {
    }
}
