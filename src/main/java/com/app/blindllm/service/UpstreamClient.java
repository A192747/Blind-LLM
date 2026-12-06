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
            return base + "/v1" + suffix;
        }
        return base + suffix;
    }

    private static long elapsedMillis(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000L;
    }

    private void applyAuthorization(HttpHeaders headers, String clientAuthorization) {
        String authorization = clientAuthorization;
        if (!StringUtils.hasText(authorization)) {
            String configuredKey = properties.getUpstream().getApiKey();
            if (StringUtils.hasText(configuredKey)) {
                String key = configuredKey.trim();
                authorization = key.regionMatches(true, 0, "Bearer ", 0, 7)
                        ? key
                        : "Bearer " + key;
            }
        }
        if (StringUtils.hasText(authorization)) {
            headers.set(HttpHeaders.AUTHORIZATION, authorization);
        }
    }

    public record UpstreamResponse(HttpStatusCode status, String body, MediaType contentType) {
    }
}
