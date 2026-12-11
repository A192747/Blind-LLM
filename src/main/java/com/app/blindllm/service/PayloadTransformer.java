package com.app.blindllm.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Applies replacement rules to request and response payloads without knowing
 * anything about a specific provider.
 *
 * <p>JSON bodies are traversed recursively over string values. SSE and NDJSON
 * responses are processed frame by frame, so replacements and denied tool
 * calls are handled there too. The response is returned in a single piece
 * rather than relayed incrementally.</p>
 *
 * <p>Request history is scrubbed before it leaves the proxy: a forbidden path
 * found in a message or tool call is replaced with {@code [REDACTED]} instead
 * of rejecting the whole conversation. A response tool call that references a
 * forbidden path is removed, so the client never executes it, while ordinary
 * assistant text and the rest of the dialogue stay intact.</p>
 */
@Service
public class PayloadTransformer {

    private static final Logger log = LoggerFactory.getLogger(PayloadTransformer.class);
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private final JsonMapper jsonMapper;
    private final ReplacementService replacementService;
    private final PathAccessGuard pathAccessGuard;

    public PayloadTransformer(JsonMapper jsonMapper,
                              ReplacementService replacementService,
                              PathAccessGuard pathAccessGuard) {
        this.jsonMapper = jsonMapper;
        this.replacementService = replacementService;
        this.pathAccessGuard = pathAccessGuard;
    }

    /**
     * Anonymizes a request body. JSON string values are transformed
     * recursively; text bodies are transformed as plain text. Multimodal and
     * tool-call payloads are covered because they are just nested JSON.
     *
     * <p>Upstream streaming is always disabled: when the request contains a
     * {@code stream} field, it is set to {@code false} and
     * {@code stream_options} is removed. The provider therefore returns one
     * complete JSON response. If the client asked for streaming, the proxy
     * converts that complete response into a single SSE event.</p>
     */
    public PreparedRequest anonymizeRequest(byte[] body, MediaType contentType) {
        if (isEmpty(body)) {
            return new PreparedRequest(body, false, false);
        }
        if (isJson(contentType) || looksLikeJson(body)) {
            JsonNode root;
            try {
                root = jsonMapper.readTree(body);
            } catch (RuntimeException exception) {
                throw new InvalidPayloadException("Request body is not valid JSON");
            }
            if (root == null) {
                return new PreparedRequest(body, false, false);
            }

            boolean clientRequestedStream = root.isObject()
                    && root.path("stream").isBoolean()
                    && root.path("stream").asBoolean(false);
            if (root.isObject() && root.has("stream")) {
                ObjectNode object = (ObjectNode) root;
                object.put("stream", false);
                object.remove("stream_options");
            }

            EditTracker edits = new EditTracker();
            PathAccessGuard.RedactionResult redaction = pathAccessGuard.redactRequest(root);
            if (redaction.changed()) {
                edits.markEdited();
            }
            JsonNode transformed = transform(redaction.node(), true, edits);
            return new PreparedRequest(writeJson(transformed), clientRequestedStream, edits.edited());
        }
        if (isText(contentType)) {
            Charset charset = charset(contentType);
            String text = new String(body, charset);
            String redacted = pathAccessGuard.redactText(text);
            String anonymized = replacementService.anonymize(redacted);
            return new PreparedRequest(
                    anonymized.getBytes(charset), false, !anonymized.equals(text));
        }
        return new PreparedRequest(body, false, false);
    }

    /**
     * Result of preparing an outbound request.
     *
     * @param body                   anonymized request body
     * @param clientRequestedStream  whether the client asked for an SSE response
     * @param edited                 whether at least one replacement changed the request
     */
    public record PreparedRequest(byte[] body, boolean clientRequestedStream, boolean edited) {
    }

    /**
     * Restores replacements in an upstream response. Supports JSON, SSE,
     * NDJSON and other text responses.
     */
    public byte[] deanonymizeResponse(byte[] body, MediaType contentType) {
        if (isEmpty(body)) {
            return body;
        }
        if (isJson(contentType)) {
            JsonNode root;
            try {
                root = jsonMapper.readTree(body);
            } catch (RuntimeException exception) {
                log.debug("Upstream JSON response could not be parsed; restoring as text");
                return deanonymizeText(body, contentType);
            }
            if (root == null) {
                return body;
            }
            JsonNode transformed = transform(root, false);
            pathAccessGuard.sanitizeResponseToolCalls(transformed);
            return writeJson(transformed);
        }
        if (isNdjson(contentType)) {
            return deanonymizeFrames(body, contentType, false);
        }
        if (isEventStream(contentType)) {
            return deanonymizeFrames(body, contentType, true);
        }
        if (isText(contentType)) {
            return deanonymizeText(body, contentType);
        }
        if (contentType == null && looksLikeJson(body)) {
            JsonNode root;
            try {
                root = jsonMapper.readTree(body);
            } catch (RuntimeException ignored) {
                // Not JSON after all; leave an unknown binary body untouched.
                return body;
            }
            if (root != null) {
                JsonNode transformed = transform(root, false);
                pathAccessGuard.sanitizeResponseToolCalls(transformed);
                return writeJson(transformed);
            }
        }
        return body;
    }

    /**
     * Converts one complete chat-completion JSON response into an SSE stream.
     * The upstream call is deliberately non-streaming, so all placeholders are
     * already restored and the client receives the whole answer at once.
     *
     * <p>The event layout matches a normal OpenAI stream: a role chunk, a
     * content chunk, an optional tool-call chunk, a finish chunk, then
     * {@code [DONE]}.</p>
     *
     * <p>Returns {@code null} when the body is not a usable completion, so the
     * caller can pass the original JSON through unchanged.</p>
     */
    public byte[] toSseCompletion(byte[] json) {
        JsonNode root;
        try {
            root = jsonMapper.readTree(json);
        } catch (RuntimeException exception) {
            return null;
        }
        if (root == null || !root.isObject()) {
            return null;
        }
        JsonNode choicesNode = root.path("choices");
        if (!choicesNode.isArray() || choicesNode.size() == 0) {
            return null;
        }

        String id = root.path("id").asString("chatcmpl-" + UUID.randomUUID());
        JsonNode createdNode = root.path("created");
        long created = createdNode.isNumber()
                ? createdNode.asLong()
                : System.currentTimeMillis() / 1000L;
        String model = root.path("model").asString("");

        StringBuilder stream = new StringBuilder();
        for (int i = 0; i < choicesNode.size(); i++) {
            JsonNode choice = choicesNode.get(i);
            JsonNode message = choice.path("message");
            JsonNode indexNode = choice.path("index");
            int index = indexNode.isNumber() ? indexNode.asInt() : i;

            ObjectNode roleChunk = chunk(id, created, model);
            ObjectNode roleChoice = roleChunk.putArray("choices").addObject();
            roleChoice.put("index", index);
            roleChoice.putObject("delta").put("role", "assistant");
            roleChoice.putNull("finish_reason");
            appendEvent(stream, roleChunk);

            String reasoning = messageContent(message, "reasoning_content");
            if (reasoning.isEmpty()) {
                reasoning = messageContent(message, "reasoning");
            }
            if (!reasoning.isEmpty()) {
                ObjectNode reasoningChunk = chunk(id, created, model);
                ObjectNode reasoningChoice = reasoningChunk.putArray("choices").addObject();
                reasoningChoice.put("index", index);
                reasoningChoice.putObject("delta").put("reasoning_content", reasoning);
                reasoningChoice.putNull("finish_reason");
                appendEvent(stream, reasoningChunk);
            }

            String content = messageContent(message, "content");
            if (!content.isEmpty()) {
                ObjectNode contentChunk = chunk(id, created, model);
                ObjectNode contentChoice = contentChunk.putArray("choices").addObject();
                contentChoice.put("index", index);
                contentChoice.putObject("delta").put("content", content);
                contentChoice.putNull("finish_reason");
                appendEvent(stream, contentChunk);
            }

            boolean hasToolCalls = appendToolCallChunk(stream, message, id, created, model, index);

            ObjectNode finishChunk = chunk(id, created, model);
            ObjectNode finishChoice = finishChunk.putArray("choices").addObject();
            finishChoice.put("index", index);
            finishChoice.putObject("delta");
            JsonNode finishReason = choice.path("finish_reason");
            if (finishReason.isTextual() && !finishReason.asText().isBlank()) {
                finishChoice.put("finish_reason", finishReason.asText());
            } else {
                finishChoice.put("finish_reason", hasToolCalls ? "tool_calls" : "stop");
            }
            appendEvent(stream, finishChunk);
        }

        stream.append("data: [DONE]\n\n");
        return stream.toString().getBytes(StandardCharsets.UTF_8);
    }

    private boolean appendToolCallChunk(StringBuilder stream, JsonNode message,
                                        String id, long created, String model, int index) {
        ArrayNode toolCalls = normalizeToolCalls(message);
        if (toolCalls == null) {
            return false;
        }
        ObjectNode toolChunk = chunk(id, created, model);
        ObjectNode toolChoice = toolChunk.putArray("choices").addObject();
        toolChoice.put("index", index);
        toolChoice.putObject("delta").set("tool_calls", toolCalls);
        toolChoice.putNull("finish_reason");
        appendEvent(stream, toolChunk);
        return true;
    }

    private ArrayNode normalizeToolCalls(JsonNode message) {
        JsonNode toolCalls = message.path("tool_calls");
        if (toolCalls.isArray() && toolCalls.size() > 0) {
            ArrayNode outCalls = NODES.arrayNode();
            for (int index = 0; index < toolCalls.size(); index++) {
                JsonNode call = toolCalls.get(index);
                if (!call.isObject()) {
                    continue;
                }
                ObjectNode outCall = outCalls.addObject();
                JsonNode callIndex = call.path("index");
                outCall.put("index", callIndex.isNumber() ? callIndex.asInt() : index);
                copy(call, outCall, "id");
                JsonNode type = call.path("type");
                outCall.put("type", type.isTextual() ? type.asText() : "function");
                copy(call, outCall, "extra_content");
                copyFunction(call.path("function"), outCall);
            }
            return outCalls.size() > 0 ? outCalls : null;
        }

        JsonNode legacyCall = message.path("function_call");
        if (legacyCall.isObject()) {
            ArrayNode outCalls = NODES.arrayNode();
            ObjectNode outCall = outCalls.addObject();
            outCall.put("index", 0);
            outCall.put("type", "function");
            copyFunction(legacyCall, outCall);
            return outCalls;
        }
        return null;
    }

    private void copyFunction(JsonNode function, ObjectNode outCall) {
        if (!function.isObject()) {
            return;
        }
        ObjectNode outFunction = outCall.putObject("function");
        copy(function, outFunction, "name");
        JsonNode arguments = function.path("arguments");
        if (arguments.isTextual()) {
            outFunction.put("arguments", arguments.asText());
        } else if (!arguments.isMissingNode() && !arguments.isNull()) {
            outFunction.put("arguments", jsonMapper.writeValueAsString(arguments));
        }
    }

    private static String messageContent(JsonNode message, String field) {
        JsonNode value = message.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return "";
        }
        if (value.isTextual()) {
            return value.asText();
        }
        if (value.isArray()) {
            StringBuilder text = new StringBuilder();
            for (JsonNode part : value) {
                if (!part.isObject()) {
                    continue;
                }
                JsonNode partText = part.path("text");
                if (partText.isTextual()) {
                    if (!text.isEmpty()) {
                        text.append('\n');
                    }
                    text.append(partText.asText());
                }
            }
            return text.toString();
        }
        return "";
    }

    private static ObjectNode chunk(String id, long created, String model) {
        ObjectNode chunk = NODES.objectNode();
        chunk.put("id", id);
        chunk.put("object", "chat.completion.chunk");
        chunk.put("created", created);
        chunk.put("model", model);
        return chunk;
    }

    private void appendEvent(StringBuilder stream, ObjectNode chunk) {
        stream.append("data: ");
        stream.append(jsonMapper.writeValueAsString(chunk));
        stream.append("\n\n");
    }

    private static void copy(JsonNode source, ObjectNode target, String field) {
        JsonNode value = source.path(field);
        if (!value.isMissingNode() && !value.isNull()) {
            target.set(field, value);
        }
    }

    private JsonNode transform(JsonNode node, boolean anonymize) {
        return transform(node, anonymize, null);
    }

    private JsonNode transform(JsonNode node, boolean anonymize, EditTracker edits) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isString()) {
            return NODES.textNode(apply(node.asString(), anonymize, edits));
        }
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            for (Map.Entry<String, JsonNode> entry : List.copyOf(object.properties())) {
                JsonNode value = entry.getValue();
                if (value.isString()) {
                    object.put(entry.getKey(), apply(value.asString(), anonymize, edits));
                } else {
                    transform(value, anonymize, edits);
                }
            }
            return object;
        }
        if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            for (int index = 0; index < array.size(); index++) {
                JsonNode value = array.get(index);
                if (value.isString()) {
                    array.set(index, NODES.textNode(apply(value.asString(), anonymize, edits)));
                } else {
                    transform(value, anonymize, edits);
                }
            }
            return array;
        }
        return node;
    }

    private String apply(String text, boolean anonymize, EditTracker edits) {
        String result = anonymize
                ? replacementService.anonymize(text)
                : replacementService.deanonymize(text);
        if (edits != null && anonymize && !result.equals(text)) {
            edits.markEdited();
        }
        return result;
    }

    /**
     * Tracks whether request anonymization changed at least one string value.
     */
    private static final class EditTracker {

        private boolean edited;

        void markEdited() {
            edited = true;
        }

        boolean edited() {
            return edited;
        }
    }

    private byte[] writeJson(JsonNode node) {
        return jsonMapper.writeValueAsBytes(node);
    }

    private byte[] deanonymizeText(byte[] body, MediaType contentType) {
        Charset charset = charset(contentType);
        return replacementService.deanonymize(new String(body, charset)).getBytes(charset);
    }

    /**
     * Processes SSE or NDJSON one line at a time. Each JSON frame is restored
     * and checked for denied tool calls; a line that is not JSON is restored
     * as plain text so an upstream quirk does not break the stream.
     */
    private byte[] deanonymizeFrames(byte[] body, MediaType contentType, boolean sse) {
        Charset charset = charset(contentType);
        String text = new String(body, charset);
        StringBuilder output = new StringBuilder(text.length());
        for (String lineWithEnding : text.split("(?<=\\n)", -1)) {
            String ending = "";
            String line = lineWithEnding;
            if (line.endsWith("\r\n")) {
                ending = "\r\n";
                line = line.substring(0, line.length() - 2);
            } else if (line.endsWith("\n")) {
                ending = "\n";
                line = line.substring(0, line.length() - 1);
            }
            String processed = sse ? processSseLine(line) : processNdjsonLine(line);
            output.append(processed).append(ending);
        }
        return output.toString().getBytes(charset);
    }

    private String processSseLine(String line) {
        if (!line.startsWith("data:")) {
            return line;
        }
        String rest = line.substring("data:".length());
        String spacing = rest.startsWith(" ") ? " " : "";
        String payload = spacing.isEmpty() ? rest : rest.substring(1);
        if (payload.isBlank() || "[DONE]".equals(payload.strip())) {
            return line;
        }
        return "data:" + spacing + deanonymizeJsonFrame(payload);
    }

    private String processNdjsonLine(String line) {
        return line.isBlank() ? line : deanonymizeJsonFrame(line);
    }

    private String deanonymizeJsonFrame(String text) {
        JsonNode root;
        try {
            root = jsonMapper.readTree(text);
        } catch (RuntimeException exception) {
            return replacementService.deanonymize(text);
        }
        if (root == null) {
            return replacementService.deanonymize(text);
        }
        JsonNode transformed = transform(root, false);
        pathAccessGuard.sanitizeResponseToolCalls(transformed);
        return jsonMapper.writeValueAsString(transformed);
    }

    private static boolean isEmpty(byte[] body) {
        return body == null || body.length == 0;
    }

    public static boolean isJson(MediaType contentType) {
        if (contentType == null) {
            return false;
        }
        String subtype = contentType.getSubtype().toLowerCase(Locale.ROOT);
        return "json".equals(subtype) || subtype.endsWith("+json");
    }

    private static boolean isNdjson(MediaType contentType) {
        if (contentType == null) {
            return false;
        }
        String subtype = contentType.getSubtype().toLowerCase(Locale.ROOT);
        return "x-ndjson".equals(subtype)
                || "ndjson".equals(subtype)
                || "jsonl".equals(subtype);
    }

    private static boolean isEventStream(MediaType contentType) {
        return contentType != null
                && "event-stream".equals(contentType.getSubtype().toLowerCase(Locale.ROOT));
    }

    private static boolean isText(MediaType contentType) {
        return contentType != null && "text".equalsIgnoreCase(contentType.getType());
    }

    private static Charset charset(MediaType contentType) {
        Charset charset = contentType == null ? null : contentType.getCharset();
        return charset == null ? StandardCharsets.UTF_8 : charset;
    }

    private static boolean looksLikeJson(byte[] body) {
        for (byte value : body) {
            if (value == ' ' || value == '\n' || value == '\r' || value == '\t') {
                continue;
            }
            return value == '{' || value == '[';
        }
        return false;
    }
}
