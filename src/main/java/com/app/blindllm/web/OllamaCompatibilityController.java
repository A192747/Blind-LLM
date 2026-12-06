package com.app.blindllm.web;

import com.app.blindllm.config.AnonymizerProperties;
import com.app.blindllm.service.ProviderHealth;
import com.app.blindllm.service.ProviderHealthService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Minimal Ollama-compatible endpoints. Some OpenAI clients (including OpenChamber's
 * Ollama-named provider) probe {@code /api/tags} even when they send chat requests
 * to the OpenAI-compatible endpoint.
 */
@RestController
public class OllamaCompatibilityController {

    private final ProviderHealthService providerHealthService;
    private final AnonymizerProperties properties;
    private final JsonNodeFactory nodes = JsonNodeFactory.instance;

    public OllamaCompatibilityController(ProviderHealthService providerHealthService,
                                         AnonymizerProperties properties) {
        this.providerHealthService = providerHealthService;
        this.properties = properties;
    }

    @GetMapping("/api/tags")
    public ObjectNode tags() {
        ProviderHealth health = providerHealthService.current();
        String modifiedAt = (health.checkedAt() == null ? Instant.now() : health.checkedAt()).toString();

        ObjectNode response = nodes.objectNode();
        ArrayNode models = response.putArray("models");
        for (String id : health.models()) {
            ObjectNode model = models.addObject();
            model.put("name", id);
            model.put("model", id);
            model.put("modified_at", modifiedAt);
            model.put("size", 0L);
            model.put("digest", "");
            model.set("details", details());
        }
        return response;
    }

    /**
     * Ollama clients ask for model metadata before using a model. The proxy exposes
     * the same names as /api/tags, so return a minimal compatible document.
     */
    @PostMapping("/api/show")
    public ObjectNode show(@RequestBody(required = false) JsonNode request) {
        String name = "";
        if (request != null) {
            name = request.path("name").asString(request.path("model").asString(""));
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
        // OpenCode/OpenChamber treats this as the model's context window and starts
        // auto-compaction when the conversation approaches it. Prefer the real limit
        // reported by Gemini's native metadata; fall back to the configured default.
        ProviderHealth health = providerHealthService.current();
        ProviderHealth.ModelLimits limits = health.modelLimits().get(normalizeModelId(name));
        long contextLength = limits != null && limits.contextLength() > 0
                ? limits.contextLength()
                : properties.getOllama().getContextLength();
        long maxOutputTokens = limits != null && limits.maxOutputTokens() > 0
                ? limits.maxOutputTokens()
                : properties.getOllama().getMaxOutputTokens();
        modelInfo.put("general.context_length", contextLength);
        modelInfo.put("general.max_output_length", maxOutputTokens);

        ArrayNode capabilities = response.putArray("capabilities");
        for (String capability : properties.getOllama().getCapabilities()) {
            capabilities.add(capability);
        }
        return response;
    }

    private static String normalizeModelId(String id) {
        return id.startsWith("models/") ? id.substring("models/".length()) : id;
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

    @GetMapping("/api/version")
    public Map<String, String> version() {
        return Map.of("version", "blind-llm");
    }

    @GetMapping("/api/ps")
    public Map<String, List<String>> running() {
        return Map.of("models", List.of());
    }
}
