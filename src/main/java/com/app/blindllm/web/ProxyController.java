package com.app.blindllm.web;

import com.app.blindllm.config.AnonymizerProperties;
import com.app.blindllm.service.AnonymizerService;
import com.app.blindllm.service.UpstreamClient;
import com.app.blindllm.service.UpstreamClient.UpstreamResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
public class ProxyController {

    private static final Logger log = LoggerFactory.getLogger(ProxyController.class);

    public static final String SYSTEM_INSTRUCTION =
            "CRITICAL: Preserve all placeholders formatted like {{TAG_N}} strictly unchanged in your answer. "
                    + "Do not translate, modify, or remove brackets.";

    private final AnonymizerService anonymizerService;
    private final UpstreamClient upstreamClient;
    private final AnonymizerProperties properties;
    private final JsonMapper jsonMapper;
    private final JsonNodeFactory nodes = JsonNodeFactory.instance;

    public ProxyController(AnonymizerService anonymizerService,
                           UpstreamClient upstreamClient,
                           AnonymizerProperties properties,
                           JsonMapper jsonMapper) {
        this.anonymizerService = anonymizerService;
        this.upstreamClient = upstreamClient;
        this.properties = properties;
        this.jsonMapper = jsonMapper;
    }

    @PostMapping(
            path = {"/v1/chat/completions", "/chat/completions"},
            consumes = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<?> chatCompletions(
            @RequestBody JsonNode requestBody,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization) {

        if (!requestBody.isObject()) {
            throw new InvalidRequestException("Request body must be a JSON object");
        }

        ObjectNode outbound = ((ObjectNode) requestBody).deepCopy();
        boolean clientRequestedStream = outbound.path("stream").asBoolean(false);

        // Buffering the upstream response is required for reliable de-anonymization.
        outbound.put("stream", false);
        // stream_options is only valid together with stream=true.
        outbound.remove("stream_options");
        dropUnsupportedFields(outbound);

        if (properties.isInjectSystemInstruction()) {
            injectSystemInstruction(outbound);
        }
        anonymizeMessages(outbound);

        if (properties.isDebugLogRaw()) {
            log.info("Outgoing anonymized request:\n{}", outbound.toPrettyString());
        }

        UpstreamResponse upstream = upstreamClient.chatCompletions(authorization, outbound);
        if (!upstream.status().is2xxSuccessful()) {
            return rawResponse(upstream);
        }

        JsonNode response;
        try {
            response = jsonMapper.readTree(upstream.body());
        } catch (RuntimeException e) {
            log.warn("Upstream returned a non-JSON response: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(errorBody("Upstream returned a non-JSON response"));
        }
        if (response == null || !response.isObject()) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(errorBody("Upstream returned an unexpected JSON payload"));
        }

        deanonymizeResponse(response);

        if (clientRequestedStream) {
            return toSse(response);
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(response);
    }

    @GetMapping({"/v1/models", "/models"})
    public ResponseEntity<String> models(
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        UpstreamResponse upstream = upstreamClient.models(authorization);
        return rawResponse(upstream);
    }

    private ResponseEntity<String> rawResponse(UpstreamResponse upstream) {
        MediaType contentType = upstream.contentType() != null
                ? upstream.contentType()
                : MediaType.APPLICATION_JSON;
        return ResponseEntity.status(upstream.status())
                .contentType(contentType)
                .body(upstream.body());
    }

    private void dropUnsupportedFields(ObjectNode request) {
        for (String field : properties.getUpstream().getDropRequestFields()) {
            if (field != null && !field.isBlank()) {
                request.remove(field.trim());
            }
        }
    }

    private void injectSystemInstruction(ObjectNode request) {
        ArrayNode messages;
        JsonNode existingMessages = request.get("messages");
        if (existingMessages != null && existingMessages.isArray()) {
            messages = (ArrayNode) existingMessages;
        } else {
            messages = nodes.arrayNode();
            request.set("messages", messages);
        }

        for (JsonNode message : messages) {
            if (message.isObject() && "system".equals(message.path("role").asString())) {
                ObjectNode systemMessage = (ObjectNode) message;
                JsonNode content = systemMessage.get("content");
                if (content == null || content.isNull()) {
                    systemMessage.put("content", SYSTEM_INSTRUCTION);
                } else if (content.isString()) {
                    String existing = content.asString();
                    systemMessage.put("content",
                            existing.isBlank() ? SYSTEM_INSTRUCTION : existing + "\n\n" + SYSTEM_INSTRUCTION);
                } else if (content.isArray()) {
                    ((ArrayNode) content).add(textPart(SYSTEM_INSTRUCTION));
                } else {
                    systemMessage.put("content", SYSTEM_INSTRUCTION);
                }
                return;
            }
        }

        ObjectNode systemMessage = nodes.objectNode();
        systemMessage.put("role", "system");
        systemMessage.put("content", SYSTEM_INSTRUCTION);
        messages.insert(0, systemMessage);
    }

    private void anonymizeMessages(ObjectNode request) {
        JsonNode messages = request.get("messages");
        if (messages == null || !messages.isArray()) {
            return;
        }
        for (JsonNode message : messages) {
            if (message.isObject()) {
                anonymizeMessageContent((ObjectNode) message);
            }
        }
    }

    private void anonymizeMessageContent(ObjectNode message) {
        JsonNode content = message.get("content");
        if (content != null && !content.isNull()) {
            if (content.isString()) {
                message.put("content", anonymizerService.anonymize(content.asString()));
            } else if (content.isArray()) {
                for (JsonNode part : content) {
                    if (!part.isObject()) {
                        continue;
                    }
                    JsonNode text = part.get("text");
                    if (text == null || !text.isString()) {
                        continue;
                    }
                    String type = part.path("type").asString("");
                    if (type.isEmpty() || "text".equals(type) || "input_text".equals(type)) {
                        ((ObjectNode) part).put("text", anonymizerService.anonymize(text.asString()));
                    }
                }
            }
        }
        transformToolCalls(message, true);
    }

    private void deanonymizeResponse(JsonNode response) {
        JsonNode choices = response.get("choices");
        if (choices == null || !choices.isArray()) {
            return;
        }
        for (JsonNode choice : choices) {
            if (!choice.isObject()) {
                continue;
            }
            JsonNode message = choice.get("message");
            if (message != null && message.isObject()) {
                deanonymizeMessageContent((ObjectNode) message);
            }
            // Some OpenAI-compatible providers use "delta" even for buffered responses.
            JsonNode delta = choice.get("delta");
            if (delta != null && delta.isObject()) {
                deanonymizeMessageContent((ObjectNode) delta);
            }
        }
    }

    private void deanonymizeMessageContent(ObjectNode message) {
        JsonNode content = message.get("content");
        if (content != null && !content.isNull()) {
            if (content.isString()) {
                message.put("content", anonymizerService.deanonymize(content.asString()));
            } else if (content.isArray()) {
                for (JsonNode part : content) {
                    if (!part.isObject()) {
                        continue;
                    }
                    JsonNode text = part.get("text");
                    if (text != null && text.isString()) {
                        ((ObjectNode) part).put("text", anonymizerService.deanonymize(text.asString()));
                    }
                }
            }
        }
        transformToolCalls(message, false);
    }

    /**
     * Tool call arguments are JSON strings sent back to the client verbatim. Restore
     * PII there as well, otherwise a file written by an agent keeps
     * {@code {{PERSON_1}}} instead of the original value. The same traversal is used
     * in the opposite direction for tool calls replayed in the request history.
     */
    private void transformToolCalls(ObjectNode message, boolean anonymize) {
        JsonNode toolCalls = message.get("tool_calls");
        if (toolCalls != null && toolCalls.isArray()) {
            for (JsonNode toolCall : toolCalls) {
                if (toolCall.isObject()) {
                    JsonNode function = toolCall.get("function");
                    if (function != null && function.isObject()) {
                        transformFunctionArguments((ObjectNode) function, anonymize);
                    }
                }
            }
        }
        JsonNode functionCall = message.get("function_call");
        if (functionCall != null && functionCall.isObject()) {
            transformFunctionArguments((ObjectNode) functionCall, anonymize);
        }
    }

    private void transformFunctionArguments(ObjectNode function, boolean anonymize) {
        JsonNode arguments = function.get("arguments");
        if (arguments == null || arguments.isNull()) {
            return;
        }
        if (arguments.isString()) {
            function.put("arguments", transformJsonString(arguments.asString(), anonymize));
        } else if (arguments.isObject() || arguments.isArray()) {
            transformTextValues(arguments, anonymize);
        }
    }

    private String transformJsonString(String raw, boolean anonymize) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        try {
            JsonNode parsed = jsonMapper.readTree(raw);
            if (parsed != null) {
                if (parsed.isString()) {
                    return jsonMapper.writeValueAsString(transformText(parsed.asString(), anonymize));
                }
                if (parsed.isObject() || parsed.isArray()) {
                    transformTextValues(parsed, anonymize);
                    return jsonMapper.writeValueAsString(parsed);
                }
            }
        } catch (RuntimeException ignored) {
            // Not JSON: fall back to a plain text replacement.
        }
        return transformText(raw, anonymize);
    }

    private void transformTextValues(JsonNode node, boolean anonymize) {
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            for (Map.Entry<String, JsonNode> entry : List.copyOf(object.properties())) {
                JsonNode value = entry.getValue();
                if (value.isString()) {
                    object.put(entry.getKey(), transformText(value.asString(), anonymize));
                } else {
                    transformTextValues(value, anonymize);
                }
            }
        } else if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            for (int i = 0; i < array.size(); i++) {
                JsonNode value = array.get(i);
                if (value.isString()) {
                    array.set(i, nodes.textNode(transformText(value.asString(), anonymize)));
                } else {
                    transformTextValues(value, anonymize);
                }
            }
        }
    }

    private String transformText(String text, boolean anonymize) {
        return anonymize ? anonymizerService.anonymize(text) : anonymizerService.deanonymize(text);
    }

    /**
     * Converts a buffered OpenAI chat completion response into a valid SSE stream.
     * The upstream call is deliberately non-streaming, so all placeholders are already restored.
     */
    private ResponseEntity<String> toSse(JsonNode response) {
        String id = response.path("id").asString("chatcmpl-" + UUID.randomUUID());
        long created = response.path("created").asLong(System.currentTimeMillis() / 1000L);
        String model = response.path("model").asString("");

        StringBuilder stream = new StringBuilder();
        JsonNode choices = response.path("choices");
        if (choices.isArray()) {
            for (int i = 0; i < choices.size(); i++) {
                JsonNode choice = choices.get(i);
                int index = choice.path("index").asInt(i);
                JsonNode message = choice.path("message");
                String content = messageContent(message);

                ObjectNode roleChunk = chunk(id, created, model, index);
                ObjectNode roleChoice = roleChunk.putArray("choices").addObject();
                roleChoice.put("index", index);
                roleChoice.putObject("delta").put("role", "assistant");
                roleChoice.putNull("finish_reason");
                appendEvent(stream, roleChunk);

                if (!content.isEmpty()) {
                    ObjectNode contentChunk = chunk(id, created, model, index);
                    ObjectNode contentChoice = contentChunk.putArray("choices").addObject();
                    contentChoice.put("index", index);
                    contentChoice.putObject("delta").put("content", content);
                    contentChoice.putNull("finish_reason");
                    appendEvent(stream, contentChunk);
                }

                JsonNode toolCalls = message.get("tool_calls");
                if (toolCalls != null && toolCalls.isArray() && !toolCalls.isEmpty()) {
                    ObjectNode toolChunk = chunk(id, created, model, index);
                    ObjectNode toolChoice = toolChunk.putArray("choices").addObject();
                    toolChoice.put("index", index);
                    ObjectNode delta = toolChoice.putObject("delta");
                    delta.set("tool_calls", toolCalls.deepCopy());
                    toolChoice.putNull("finish_reason");
                    appendEvent(stream, toolChunk);
                }

                ObjectNode finishChunk = chunk(id, created, model, index);
                ObjectNode finishChoice = finishChunk.putArray("choices").addObject();
                finishChoice.put("index", index);
                finishChoice.putObject("delta");
                finishChoice.put("finish_reason", choice.path("finish_reason").asString("stop"));
                appendEvent(stream, finishChunk);
            }
        }

        stream.append("data: [DONE]\n\n");

        return ResponseEntity.ok()
                .contentType(new MediaType("text", "event-stream", StandardCharsets.UTF_8))
                .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                .body(stream.toString());
    }

    private ObjectNode chunk(String id, long created, String model, int index) {
        ObjectNode chunk = nodes.objectNode();
        chunk.put("id", id);
        chunk.put("object", "chat.completion.chunk");
        chunk.put("created", created);
        chunk.put("model", model);
        return chunk;
    }

    private String messageContent(JsonNode message) {
        if (message == null || message.isMissingNode() || message.isNull()) {
            return "";
        }
        JsonNode content = message.get("content");
        if (content == null || content.isNull()) {
            return "";
        }
        if (content.isString()) {
            return content.asString();
        }
        if (content.isArray()) {
            StringBuilder text = new StringBuilder();
            for (JsonNode part : content) {
                if (part.isObject()) {
                    JsonNode value = part.get("text");
                    if (value != null && value.isString()) {
                        if (!text.isEmpty()) {
                            text.append('\n');
                        }
                        text.append(value.asString());
                    }
                }
            }
            return text.toString();
        }
        return "";
    }

    private void appendEvent(StringBuilder stream, ObjectNode chunk) {
        stream.append("data: ")
                .append(jsonMapper.writeValueAsString(chunk))
                .append("\n\n");
    }

    private ObjectNode textPart(String text) {
        ObjectNode part = nodes.objectNode();
        part.put("type", "text");
        part.put("text", text);
        return part;
    }

    private ObjectNode errorBody(String message) {
        ObjectNode error = nodes.objectNode();
        error.putObject("error")
                .put("message", message)
                .put("type", "upstream_error");
        return error;
    }
}
