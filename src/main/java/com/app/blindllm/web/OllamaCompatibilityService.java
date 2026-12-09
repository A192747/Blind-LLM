package com.app.blindllm.web;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Minimal Ollama compatibility for clients that use an Ollama provider type even
 * when their chat endpoint is an OpenAI-compatible API.
 *
 * <p>Such clients append {@code /api/tags}, {@code /api/show},
 * {@code /api/version} and {@code /api/ps} to their configured base URL. For a
 * base URL like {@code /generativelanguage.googleapis.com/v1beta/openai} those
 * requests would otherwise reach the provider and return 404.</p>
 *
 * <p>The handler is only active for non-local targets. A real local Ollama
 * ({@code /localhost:11434/api/tags}) is always proxied untouched.</p>
 */
@Service
public class OllamaCompatibilityService {

    private static final Logger log = LoggerFactory.getLogger(OllamaCompatibilityService.class);

    private static final String TAGS = "/api/tags";
    private static final String SHOW = "/api/show";
    private static final String VERSION = "/api/version";
    private static final String PS = "/api/ps";

    private static final long DEFAULT_CONTEXT_LENGTH = 200_000L;
    private static final long DEFAULT_MAX_OUTPUT_TOKENS = 32_768L;

    private final RestClient.Builder restClientBuilder;
    private final JsonMapper jsonMapper;
    private final JsonNodeFactory nodes = JsonNodeFactory.instance;

    public OllamaCompatibilityService(RestClient.Builder restClientBuilder, JsonMapper jsonMapper) {
        this.restClientBuilder = restClientBuilder;
        this.jsonMapper = jsonMapper;
    }

    public boolean supports(ProxyTarget target, String method) {
        if (target.isLocal()) {
            return false;
        }
        String path = target.path();
        if ("GET".equalsIgnoreCase(method)) {
            return path.endsWith(TAGS) || path.endsWith(VERSION) || path.endsWith(PS);
        }
        if ("POST".equalsIgnoreCase(method)) {
            return path.endsWith(SHOW);
        }
        return false;
    }

    public ResponseEntity<byte[]> handle(HttpServletRequest request, ProxyTarget target) throws IOException {
        String path = target.path();
        if (path.endsWith(TAGS)) {
            return tags(request, target);
        }
        if (path.endsWith(SHOW)) {
            return show(request);
        }
        if (path.endsWith(VERSION)) {
            ObjectNode response = nodes.objectNode();
            response.put("version", "blind-llm");
            return json(response);
        }
        ObjectNode response = nodes.objectNode();
        response.putArray("models");
        return json(response);
    }

    /**
     * Reads the model list from the OpenAI-compatible {@code <base>/models}
     * endpoint and exposes it in Ollama's {@code /api/tags} shape. Provider
     * credentials are forwarded unchanged.
     */
    private ResponseEntity<byte[]> tags(HttpServletRequest request, ProxyTarget target) {
        List<String> modelIds = discoverModels(request, target);
        ObjectNode response = nodes.objectNode();
        ArrayNode models = response.putArray("models");
        String modifiedAt = Instant.now().toString();
        for (String modelId : modelIds) {
            ObjectNode model = models.addObject();
            model.put("name", modelId);
            model.put("model", modelId);
            model.put("modified_at", modifiedAt);
            model.put("size", 0L);
            model.put("digest", "");
            model.set("details", details());
        }
        return json(response);
    }

    private List<String> discoverModels(HttpServletRequest request, ProxyTarget target) {
        String basePath = target.path().substring(0, target.path().length() - TAGS.length());
        String modelsPath = (basePath.isEmpty() ? "" : basePath) + "/models";
        String query = request.getQueryString();
        String url = target.baseUrl() + modelsPath
                + (query == null || query.isEmpty() ? "" : "?" + query);

        try {
            ResponseEntity<byte[]> response = restClientBuilder.build()
                    .method(HttpMethod.GET)
                    .uri(URI.create(url))
                    .headers(headers -> headers.putAll(ProxyController.forwardRequestHeaders(request)))
                    .retrieve()
                    .toEntity(byte[].class);

            if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                return extractModelIds(response.getBody());
            }
        } catch (RestClientException | IllegalArgumentException exception) {
            // Do not log the message: the URL may contain an API key in its query.
            log.debug("Ollama compatibility model discovery failed for {}", target.safeValue());
        }
        return List.of();
    }

    private List<String> extractModelIds(byte[] body) {
        try {
            JsonNode root = jsonMapper.readTree(body);
            Set<String> ids = new LinkedHashSet<>();
            collect(root.path("data"), ids);
            collect(root.path("models"), ids);
            return List.copyOf(ids);
        } catch (RuntimeException exception) {
            return List.of();
        }
    }

    private static void collect(JsonNode array, Set<String> ids) {
        if (!array.isArray()) {
            return;
        }
        for (JsonNode item : array) {
            String id = item.isString()
                    ? item.asString()
                    : item.path("id").asString(item.path("name").asString(""));
            id = normalizeModelId(id);
            if (!id.isBlank()) {
                ids.add(id);
            }
        }
    }

    private ResponseEntity<byte[]> show(HttpServletRequest request) throws IOException {
        String name = "";
        byte[] body = request.getInputStream().readAllBytes();
        if (body.length > 0) {
            try {
                JsonNode requestNode = jsonMapper.readTree(body);
                if (requestNode != null) {
                    name = requestNode.path("name").asString(requestNode.path("model").asString(""));
                }
            } catch (RuntimeException ignored) {
                // A malformed body only means an empty model name in the response.
            }
        }

        ObjectNode response = nodes.objectNode();
        response.put("license", "");
        response.put("modelfile", "");
        response.put("parameters", "");
        response.put("template", "");
        response.set("details", details());
        response.put("modified_at", Instant.now().toString());
        response.put("size", 0L);
        response.put("digest", "");

        ObjectNode modelInfo = response.putObject("model_info");
        modelInfo.put("general.name", name);
        modelInfo.put("general.architecture", "openai");
        modelInfo.put("general.context_length", DEFAULT_CONTEXT_LENGTH);
        modelInfo.put("general.max_output_length", DEFAULT_MAX_OUTPUT_TOKENS);

        ArrayNode capabilities = response.putArray("capabilities");
        capabilities.add("completion");
        capabilities.add("tools");
        return json(response);
    }

    private ObjectNode details() {
        ObjectNode details = nodes.objectNode();
        details.put("parent_model", "");
        details.put("format", "openai");
        details.put("family", "");
        details.putArray("families").add("");
        details.put("parameter_size", "");
        details.put("quantization_level", "");
        return details;
    }

    private static String normalizeModelId(String id) {
        return id.startsWith("models/") ? id.substring("models/".length()) : id;
    }

    private ResponseEntity<byte[]> json(ObjectNode body) {
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(jsonMapper.writeValueAsBytes(body));
    }
}
