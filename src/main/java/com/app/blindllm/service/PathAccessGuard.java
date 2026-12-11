package com.app.blindllm.service;

import com.app.blindllm.config.DeniedPathsProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Applies the external denied-path rules to proxied payloads.
 *
 * <p>In an upstream response, a tool call that references a forbidden file or
 * directory is removed before the reply reaches the client. The client never
 * executes that call and never sees the forbidden path. Ordinary assistant text
 * is not inspected, so the model may say it cannot access {@code .env}.</p>
 *
 * <p>In a client request, forbidden paths are replaced with
 * {@value #REDACTED} after the JSON has been parsed. The request is not
 * rejected: the client resends the whole conversation on every turn, and a
 * denied name merely mentioned in earlier tool output (for example a directory
 * listing) must not block the session. Replacements happen inside parsed string
 * values, so JSON escaping and the validity of the outer document are
 * preserved. A tool-call {@code arguments} value that is itself JSON is parsed
 * and redacted structurally.</p>
 *
 * <p>Matching is string based on purpose. Client paths may be Unix, Windows with
 * backslashes, or JSON-escaped; resolving them through
 * {@link java.nio.file.Path} inside a Linux container would either throw or
 * misread Windows notation. The guard therefore normalizes every candidate
 * itself, resolves {@code .}/{@code ..} segments, decodes the few percent
 * escapes that can hide a separator, and only then applies globs that were
 * compiled once at startup.</p>
 *
 * <p>Two kinds of false positives are avoided:</p>
 * <ul>
 *   <li>A plain word without a slash never triggers a directory rule, so
 *       "my secrets are safe" is allowed.</li>
 *   <li>Directory segments match exactly, so {@code my_secrets/a.txt} does not
 *       match {@code **}{@code /secrets/**}.</li>
 * </ul>
 *
 * <p>A bare value such as {@code {"directory": "secrets"}} is still redacted or
 * blocked, because the whole JSON value (or object key) consists of the
 * directory name. Keys are inspected as well:
 * {@code {"files": {"/app/secrets/key": "..."}}} is denied.</p>
 */
@Service
public class PathAccessGuard {

    private static final Logger log = LoggerFactory.getLogger(PathAccessGuard.class);

    /** Placeholder written over a forbidden path or tool call. */
    public static final String REDACTED = "[REDACTED]";

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** A trailing source line number such as {@code /etc/passwd:42}. */
    private static final Pattern LINE_SUFFIX = Pattern.compile(":\\d+$");

    private static final Pattern REPEATED_SLASHES = Pattern.compile("/{2,}");

    private final JsonMapper jsonMapper;
    private final boolean checkToolCalls;
    private final List<DeniedPathRule> rules;
    private final String filePath;

    public PathAccessGuard(DeniedPathsProperties properties, JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
        this.checkToolCalls = properties.isCheckToolCalls();

        String configuredPath = properties.getFilePath();
        if (configuredPath == null || configuredPath.isBlank()) {
            this.rules = List.of();
            this.filePath = null;
            log.info("Denied-paths check is disabled: DENIED_PATHS_FILE_PATH is not set");
            return;
        }

        Path path = Path.of(configuredPath.strip()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(path)) {
            throw new IllegalStateException(
                    "Denied-paths file not found: " + path
                            + " (from DENIED_PATHS_FILE_PATH).");
        }

        List<DeniedPathRule> loaded;
        try {
            loaded = DeniedPathsFileLoader.load(path, properties.isCaseSensitive());
        } catch (IOException exception) {
            throw new IllegalStateException(
                    "Cannot read denied-paths file " + path + ": " + exception.getMessage(),
                    exception);
        }

        this.rules = List.copyOf(loaded);
        this.filePath = path.toString();
        if (rules.isEmpty()) {
            log.warn("Denied-paths file {} contains no active rules", path);
        } else {
            log.info("Loaded {} denied path rule(s) from {} (case-sensitive={}, checkToolCalls={})",
                    rules.size(), path, properties.isCaseSensitive(), checkToolCalls);
        }
    }

    public List<DeniedPathRule> rules() {
        return rules;
    }

    public String filePath() {
        return filePath;
    }

    public boolean isEnabled() {
        return !rules.isEmpty();
    }

    /**
     * Result of redacting a request tree.
     *
     * @param node    the redacted tree (usually the same instance, mutated)
     * @param changed whether at least one value or key was replaced
     */
    public record RedactionResult(JsonNode node, boolean changed) {
    }

    /**
     * Replaces denied paths and file names in the conversation history and
     * prompt fields of a request body with {@value #REDACTED}. The tree is
     * mutated in place; a new node is returned only when the root itself is a
     * textual value. Tool definitions and other protocol metadata are left
     * untouched.
     *
     * <p>String values that contain JSON (typically tool-call arguments or a
     * tool result) are parsed and redacted structurally, so the inner JSON
     * stays valid. Other strings are redacted token by token.</p>
     */
    public RedactionResult redactRequest(JsonNode root) {
        if (rules.isEmpty() || root == null) {
            return new RedactionResult(root, false);
        }
        RedactionState state = new RedactionState();
        if (!root.isObject()) {
            JsonNode result = redactNode(root, state);
            return new RedactionResult(result, state.changed);
        }
        ObjectNode object = (ObjectNode) root;
        redactMessages(object, state);
        redactGeminiContents(object, state);
        redactResponsesInput(object, state);
        redactChild(object, "prompt", state);
        redactChild(object, "system", state);
        redactChild(object, "systemInstruction", state);
        redactChild(object, "system_instruction", state);
        redactChild(object, "instructions", state);
        return new RedactionResult(root, state.changed);
    }

    private void redactMessages(ObjectNode root, RedactionState state) {
        JsonNode messages = root.path("messages");
        if (messages.isMissingNode() || messages.isNull()) {
            return;
        }
        if (!messages.isArray()) {
            redactChild(root, "messages", state);
            return;
        }
        for (JsonNode message : messages) {
            if (!message.isObject()) {
                redactNode(message, state);
                continue;
            }
            ObjectNode messageObject = (ObjectNode) message;
            JsonNode content = messageObject.path("content");
            JsonNode redactedContent = redactContent(content, state);
            if (redactedContent != content && !content.isMissingNode()) {
                messageObject.set("content", redactedContent);
            }
            redactChild(messageObject, "reasoning_content", state);
            redactChild(messageObject, "reasoning", state);

            JsonNode toolCalls = messageObject.path("tool_calls");
            if (toolCalls.isArray()) {
                for (JsonNode call : toolCalls) {
                    if (!call.isObject()) {
                        continue;
                    }
                    JsonNode function = call.path("function");
                    if (function.isObject()) {
                        redactChild((ObjectNode) function, "arguments", state);
                    }
                }
            }
            JsonNode functionCall = messageObject.path("function_call");
            if (functionCall.isObject()) {
                redactChild((ObjectNode) functionCall, "arguments", state);
            }
        }
    }

    private JsonNode redactContent(JsonNode content, RedactionState state) {
        if (content == null || content.isMissingNode() || content.isNull()) {
            return content;
        }
        if (content.isTextual()) {
            return redactNode(content, state);
        }
        if (content.isObject()) {
            return redactNode(content, state);
        }
        if (!content.isArray()) {
            return content;
        }
        ArrayNode array = (ArrayNode) content;
        for (int index = 0; index < array.size(); index++) {
            JsonNode item = array.get(index);
            if (item.isObject()) {
                redactContentBlock((ObjectNode) item, state);
            } else {
                JsonNode redacted = redactContent(item, state);
                if (redacted != item) {
                    array.set(index, redacted);
                }
            }
        }
        return array;
    }

    private void redactContentBlock(ObjectNode block, RedactionState state) {
        String type = block.path("type").asText("");
        if ("tool_use".equals(type)) {
            redactChild(block, "input", state);
            return;
        }
        if ("tool_result".equals(type)) {
            redactChild(block, "content", state);
            return;
        }
        redactChild(block, "text", state);
        redactChild(block, "thinking", state);
        redactChild(block, "refusal", state);
    }

    private void redactGeminiContents(ObjectNode root, RedactionState state) {
        JsonNode contents = root.path("contents");
        if (contents.isMissingNode() || contents.isNull()) {
            return;
        }
        if (!contents.isArray()) {
            redactChild(root, "contents", state);
            return;
        }
        for (JsonNode content : contents) {
            if (!content.isObject()) {
                redactNode(content, state);
                continue;
            }
            JsonNode parts = content.path("parts");
            if (!parts.isArray()) {
                continue;
            }
            for (JsonNode part : parts) {
                if (!part.isObject()) {
                    redactNode(part, state);
                    continue;
                }
                ObjectNode partObject = (ObjectNode) part;
                redactChild(partObject, "text", state);
                redactGeminiFunctionCall(partObject, "functionCall", state);
                redactGeminiFunctionCall(partObject, "function_call", state);
                redactGeminiFunctionResponse(partObject, "functionResponse", state);
                redactGeminiFunctionResponse(partObject, "function_response", state);
            }
        }
    }

    private void redactGeminiFunctionCall(ObjectNode part, String field, RedactionState state) {
        JsonNode functionCall = part.path(field);
        if (functionCall.isObject()) {
            redactChild((ObjectNode) functionCall, "args", state);
        }
    }

    private void redactGeminiFunctionResponse(ObjectNode part, String field,
                                              RedactionState state) {
        JsonNode functionResponse = part.path(field);
        if (functionResponse.isObject()) {
            redactChild((ObjectNode) functionResponse, "response", state);
        }
    }

    private void redactResponsesInput(ObjectNode root, RedactionState state) {
        JsonNode input = root.path("input");
        if (input.isMissingNode() || input.isNull()) {
            return;
        }
        if (input.isTextual()) {
            redactChild(root, "input", state);
            return;
        }
        if (!input.isArray()) {
            redactNode(input, state);
            return;
        }
        for (JsonNode item : input) {
            if (!item.isObject()) {
                redactNode(item, state);
                continue;
            }
            ObjectNode itemObject = (ObjectNode) item;
            String type = itemObject.path("type").asText("");
            if ("function_call".equals(type)) {
                redactChild(itemObject, "arguments", state);
            } else if ("function_call_output".equals(type)) {
                redactChild(itemObject, "output", state);
            } else {
                JsonNode content = itemObject.path("content");
                JsonNode redactedContent = redactContent(content, state);
                if (redactedContent != content && !content.isMissingNode()) {
                    itemObject.set("content", redactedContent);
                }
                redactChild(itemObject, "summary", state);
            }
        }
    }

    private JsonNode redactChild(ObjectNode object, String field, RedactionState state) {
        JsonNode value = object.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return value;
        }
        JsonNode redacted = redactNode(value, state);
        if (redacted != value) {
            object.set(field, redacted);
        }
        return redacted;
    }

    /**
     * Replaces denied paths and file names in one plain-text value.
     * The method is used for non-JSON request bodies and for text values
     * reached during structured redaction.
     */
    public String redactText(String text) {
        if (rules.isEmpty() || text == null || text.isEmpty()) {
            return text;
        }
        List<Token> matches = new ArrayList<>();
        for (Token token : tokenizeWithSpans(text)) {
            String normalized = normalizeToken(token.value());
            if (normalized.isEmpty()) {
                continue;
            }
            boolean pathContext = normalized.indexOf('/') >= 0;
            DeniedPathRule rule = firstMatch(normalized, pathContext);
            if (rule != null) {
                reportRedacted(rule, pathContext ? "path token" : "file name token");
                matches.add(token);
            }
        }
        if (matches.isEmpty()) {
            return text;
        }
        StringBuilder result = new StringBuilder(text);
        for (int index = matches.size() - 1; index >= 0; index--) {
            Token token = matches.get(index);
            result.replace(token.start(), token.end(), REDACTED);
        }
        return result.toString();
    }

    /**
     * Removes tool calls that reference a denied path from an LLM response.
     * Ordinary assistant text is not inspected. The call is removed from the
     * provider-specific array; if no tool calls remain, the finish reason is
     * adjusted so a streaming client does not wait for a call that will never
     * arrive.
     */
    public void sanitizeResponseToolCalls(JsonNode root) {
        if (rules.isEmpty() || !checkToolCalls || root == null || !root.isObject()) {
            return;
        }
        sanitizeOpenAiChoices(root.path("choices"));
        sanitizeAnthropicContent((ObjectNode) root);
        sanitizeGeminiCandidates(root.path("candidates"));
        sanitizeOpenAiOutput(root.path("output"));
    }

    private JsonNode redactNode(JsonNode node, RedactionState state) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isTextual()) {
            String text = node.asText();
            String redacted = redactStringValue(text);
            if (redacted.equals(text)) {
                return node;
            }
            state.changed = true;
            return NODES.textNode(redacted);
        }
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            for (Map.Entry<String, JsonNode> entry : List.copyOf(object.properties())) {
                String key = entry.getKey();
                JsonNode value = entry.getValue();
                JsonNode redactedValue = redactNode(value, state);
                String redactedKey = redactStructuredString(key);
                if (!redactedKey.equals(key)) {
                    state.changed = true;
                    object.remove(key);
                    object.set(redactedKey, redactedValue);
                } else if (redactedValue != value) {
                    object.set(key, redactedValue);
                }
            }
            return object;
        }
        if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            for (int index = 0; index < array.size(); index++) {
                JsonNode value = array.get(index);
                JsonNode redacted = redactNode(value, state);
                if (redacted != value) {
                    array.set(index, redacted);
                }
            }
            return array;
        }
        return node;
    }

    /**
     * Redacts one string value. A value that is itself a JSON object or array
     * (for example OpenAI tool-call {@code arguments}) is parsed and redacted
     * structurally so the serialized inner JSON remains valid.
     */
    private String redactStringValue(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String trimmed = text.stripLeading();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            JsonNode parsed = tryParse(text);
            if (parsed != null && (parsed.isObject() || parsed.isArray())) {
                if (matchJsonTree(parsed) == null) {
                    return text;
                }
                redactNode(parsed, new RedactionState());
                return jsonMapper.writeValueAsString(parsed);
            }
        }
        return redactStructuredString(text);
    }

    /**
     * Redacts one non-JSON string or JSON key. Token matches are replaced
     * first so surrounding prose stays readable. If no token matches, the
     * whole value is checked as a fallback, which handles a file path with
     * spaces that is not quoted.
     */
    private String redactStructuredString(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        // Prefer replacing only the matched token, so prose around a denied
        // path stays readable. The whole-value check is a fallback for a path
        // containing spaces, which the tokenizer cannot keep together unless
        // it is quoted.
        String redacted = redactText(text);
        if (!redacted.equals(text)) {
            return redacted;
        }
        String whole = normalizePath(text.strip());
        if (!whole.isEmpty()) {
            DeniedPathRule rule = firstMatch(whole, true);
            if (rule != null) {
                reportRedacted(rule, "structured value");
                return REDACTED;
            }
        }
        return text;
    }

    private DeniedPathRule matchJsonTree(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isTextual()) {
            return matchStructuredText(node.asText());
        }
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> entry : ((ObjectNode) node).properties()) {
                DeniedPathRule keyRule = matchStructuredText(entry.getKey());
                if (keyRule != null) {
                    return keyRule;
                }
                DeniedPathRule valueRule = matchJsonTree(entry.getValue());
                if (valueRule != null) {
                    return valueRule;
                }
            }
            return null;
        }
        if (node.isArray()) {
            for (JsonNode child : node) {
                DeniedPathRule rule = matchJsonTree(child);
                if (rule != null) {
                    return rule;
                }
            }
        }
        return null;
    }

    /**
     * Checks one JSON value or object key. Tokens carry the usual text rules;
     * additionally the whole value may be exactly a denied path or directory
     * name. The whole-value check is what makes file paths with spaces work in
     * JSON, where quotes are no longer present after parsing.
     */
    private DeniedPathRule matchStructuredText(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        DeniedPathRule rule = matchPlainText(text);
        if (rule != null) {
            return rule;
        }
        String whole = normalizePath(text.strip());
        if (whole.isEmpty()) {
            return null;
        }
        return firstMatch(whole, true);
    }

    private DeniedPathRule matchPlainText(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        for (Token token : tokenizeWithSpans(text)) {
            String normalized = normalizeToken(token.value());
            if (normalized.isEmpty()) {
                continue;
            }
            boolean pathContext = normalized.indexOf('/') >= 0;
            DeniedPathRule rule = firstMatch(normalized, pathContext);
            if (rule != null) {
                return rule;
            }
        }
        return null;
    }

    private DeniedPathRule matchToolArguments(JsonNode arguments) {
        if (arguments == null || arguments.isMissingNode() || arguments.isNull()) {
            return null;
        }
        if (arguments.isTextual()) {
            return matchToolArgumentsText(arguments.asText());
        }
        return matchJsonTree(arguments);
    }

    private DeniedPathRule matchToolArgumentsText(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String trimmed = text.stripLeading();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            JsonNode parsed = tryParse(text);
            if (parsed != null) {
                return matchJsonTree(parsed);
            }
        }
        return matchPlainText(text);
    }

    private JsonNode tryParse(String text) {
        try {
            return jsonMapper.readTree(text);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * Splits free-form text into path candidates and keeps the source span of
     * each token, so redaction can replace exactly the matched token.
     * Whitespace and punctuation separate tokens; {@code :} does not, so
     * Windows drives survive. A balanced pair of quotes keeps a path with
     * spaces together, which makes shell commands such as
     * {@code cat "/opt/My App/secret.key"} detectable.
     */
    private static List<Token> tokenizeWithSpans(String text) {
        List<Token> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char closingQuote = 0;
        int tokenStart = -1;
        for (int index = 0; index < text.length(); index++) {
            char value = text.charAt(index);
            if (closingQuote != 0) {
                if (value == closingQuote) {
                    closingQuote = 0;
                } else {
                    if (tokenStart < 0) {
                        tokenStart = index;
                    }
                    current.append(value);
                }
                continue;
            }
            if (isQuote(value)) {
                char closing = closingQuote(value);
                if (hasClosingQuote(text, index + 1, closing)) {
                    if (tokenStart < 0) {
                        tokenStart = index;
                    }
                    closingQuote = closing;
                } else {
                    flushToken(tokens, current, tokenStart, index);
                    tokenStart = -1;
                }
                continue;
            }
            if (isTokenDelimiter(value)) {
                flushToken(tokens, current, tokenStart, index);
                tokenStart = -1;
            } else {
                if (tokenStart < 0) {
                    tokenStart = index;
                }
                current.append(value);
            }
        }
        flushToken(tokens, current, tokenStart, text.length());
        return tokens;
    }

    private record Token(int start, int end, String value) {
    }

    private static boolean hasClosingQuote(String text, int from, char closing) {
        for (int index = from; index < text.length(); index++) {
            if (text.charAt(index) == closing) {
                return true;
            }
        }
        return false;
    }

    private static boolean isQuote(char value) {
        return value == '"' || value == '\'' || value == '`'
                || value == '\u2018' || value == '\u2019'
                || value == '\u201C' || value == '\u201D';
    }

    private static char closingQuote(char opening) {
        return switch (opening) {
            case '\u2018' -> '\u2019';
            case '\u201C' -> '\u201D';
            default -> opening;
        };
    }

    private static boolean isTokenDelimiter(char value) {
        return Character.isWhitespace(value)
                || value == '\u00A0'
                || "()[]{}<>=,;|&".indexOf(value) >= 0;
    }

    private static void flushToken(List<Token> tokens, StringBuilder current,
                                   int start, int end) {
        if (start >= 0 && !current.isEmpty()) {
            tokens.add(new Token(start, end, current.toString()));
        }
        current.setLength(0);
    }

    private DeniedPathRule firstMatch(String candidate, boolean allowDirectory) {
        String[] variants = variants(candidate);
        for (DeniedPathRule rule : rules) {
            if (rule.directory() && !allowDirectory) {
                continue;
            }
            for (String variant : variants) {
                if (rule.matches(variant)) {
                    return rule;
                }
            }
        }
        return null;
    }

    /**
     * Absolute and relative spellings both match an absolute pattern. The
     * extra variants keep matching predictable across clients without relying
     * on the host platform.
     */
    private static String[] variants(String candidate) {
        if (candidate.startsWith("/")) {
            String relative = candidate.substring(1);
            return relative.isEmpty() ? new String[]{candidate} : new String[]{candidate, relative};
        }
        return new String[]{candidate, "/" + candidate};
    }

    private void sanitizeOpenAiChoices(JsonNode choices) {
        if (!choices.isArray()) {
            return;
        }
        for (JsonNode choice : choices) {
            if (!choice.isObject()) {
                continue;
            }
            ObjectNode choiceObject = (ObjectNode) choice;
            boolean removed = sanitizeOpenAiMessage(choiceObject.path("message"));
            removed |= sanitizeOpenAiMessage(choiceObject.path("delta"));
            if (removed) {
                adjustOpenAiFinishReason(choiceObject);
            }
        }
    }

    private boolean sanitizeOpenAiMessage(JsonNode message) {
        if (!message.isObject()) {
            return false;
        }
        ObjectNode object = (ObjectNode) message;
        boolean removed = false;
        JsonNode toolCalls = object.path("tool_calls");
        if (toolCalls.isArray()) {
            ArrayNode array = (ArrayNode) toolCalls;
            for (int index = array.size() - 1; index >= 0; index--) {
                JsonNode call = array.get(index);
                DeniedPathRule rule = matchToolArguments(call.path("function").path("arguments"));
                if (rule != null) {
                    reportBlocked(rule, "tool-call argument");
                    array.remove(index);
                    removed = true;
                }
            }
            if (array.size() == 0) {
                object.remove("tool_calls");
            }
        }
        JsonNode functionCall = object.path("function_call");
        if (functionCall.isObject()) {
            DeniedPathRule rule = matchToolArguments(functionCall.path("arguments"));
            if (rule != null) {
                reportBlocked(rule, "function-call argument");
                object.remove("function_call");
                removed = true;
            }
        }
        return removed;
    }

    private static void adjustOpenAiFinishReason(ObjectNode choice) {
        JsonNode finishReason = choice.path("finish_reason");
        if (!finishReason.isTextual()) {
            return;
        }
        String value = finishReason.asText();
        if (!"tool_calls".equals(value) && !"function_call".equals(value)) {
            return;
        }
        if (!hasOpenAiToolCalls(choice.path("message"))
                && !hasOpenAiToolCalls(choice.path("delta"))) {
            choice.put("finish_reason", "stop");
        }
    }

    private static boolean hasOpenAiToolCalls(JsonNode message) {
        if (!message.isObject()) {
            return false;
        }
        JsonNode toolCalls = message.path("tool_calls");
        if (toolCalls.isArray() && toolCalls.size() > 0) {
            return true;
        }
        return message.path("function_call").isObject();
    }

    private void sanitizeAnthropicContent(ObjectNode root) {
        JsonNode content = root.path("content");
        if (!content.isArray()) {
            return;
        }
        ArrayNode array = (ArrayNode) content;
        boolean removed = false;
        for (int index = array.size() - 1; index >= 0; index--) {
            JsonNode item = array.get(index);
            if (item.isObject() && "tool_use".equals(item.path("type").asText(""))) {
                DeniedPathRule rule = matchJsonTree(item.path("input"));
                if (rule != null) {
                    reportBlocked(rule, "tool_use input");
                    array.remove(index);
                    removed = true;
                }
            }
        }
        if (removed && "tool_use".equals(root.path("stop_reason").asText(""))
                && !hasAnthropicToolUse(array)) {
            root.put("stop_reason", "end_turn");
        }
    }

    private static boolean hasAnthropicToolUse(ArrayNode content) {
        for (JsonNode item : content) {
            if (item.isObject() && "tool_use".equals(item.path("type").asText(""))) {
                return true;
            }
        }
        return false;
    }

    private void sanitizeGeminiCandidates(JsonNode candidates) {
        if (!candidates.isArray()) {
            return;
        }
        for (JsonNode candidate : candidates) {
            JsonNode parts = candidate.path("content").path("parts");
            if (!parts.isArray()) {
                continue;
            }
            ArrayNode array = (ArrayNode) parts;
            for (int index = array.size() - 1; index >= 0; index--) {
                JsonNode part = array.get(index);
                if (!part.isObject()) {
                    continue;
                }
                ObjectNode partObject = (ObjectNode) part;
                boolean removed = sanitizeGeminiFunctionCall(partObject, "functionCall");
                removed |= sanitizeGeminiFunctionCall(partObject, "function_call");
                if (removed) {
                    array.remove(index);
                }
            }
        }
    }

    private boolean sanitizeGeminiFunctionCall(ObjectNode part, String field) {
        JsonNode functionCall = part.path(field);
        if (!functionCall.isObject()) {
            return false;
        }
        DeniedPathRule rule = matchJsonTree(functionCall.path("args"));
        if (rule == null) {
            return false;
        }
        reportBlocked(rule, "functionCall args");
        part.remove(field);
        return true;
    }

    private void sanitizeOpenAiOutput(JsonNode output) {
        if (!output.isArray()) {
            return;
        }
        ArrayNode array = (ArrayNode) output;
        for (int index = array.size() - 1; index >= 0; index--) {
            JsonNode item = array.get(index);
            if (item.isObject() && "function_call".equals(item.path("type").asText(""))) {
                DeniedPathRule rule = matchToolArguments(item.path("arguments"));
                if (rule != null) {
                    reportBlocked(rule, "output function_call arguments");
                    array.remove(index);
                }
            }
        }
    }

    private static void reportBlocked(DeniedPathRule rule, String context) {
        // Never log the candidate itself: it is exactly the sensitive path the
        // client tried to send.
        log.warn("Blocked tool call: denied-path rule #{} matched a {} (path not logged)",
                rule.number(), context);
    }

    private static void reportRedacted(DeniedPathRule rule, String context) {
        log.warn("Redacted payload: denied-path rule #{} matched a {} (path not logged)",
                rule.number(), context);
    }

    private static String normalizeToken(String raw) {
        String normalized = normalizePath(raw);
        if (normalized.isEmpty()) {
            return normalized;
        }
        return LINE_SUFFIX.matcher(normalized).replaceFirst("");
    }

    /**
     * Normalizes a path-like string without touching the host file system.
     * Handles JSON-escaped slashes, Windows separators, the percent escapes
     * that can hide a separator, repeated slashes, and {@code .}/{@code ..}
     * segments.
     */
    static String normalizePath(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String value = raw
                .replace("\\/", "/")
                .replace("\\\\", "/")
                .replace('\\', '/');
        value = decodePercent(value);
        value = REPEATED_SLASHES.matcher(value).replaceAll("/");

        boolean absolute = value.startsWith("/");
        Deque<String> segments = new ArrayDeque<>();
        for (String segment : value.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (!segments.isEmpty()) {
                    segments.removeLast();
                }
                continue;
            }
            segments.addLast(segment);
        }

        if (segments.isEmpty()) {
            return absolute ? "/" : "";
        }
        return (absolute ? "/" : "") + String.join("/", segments);
    }

    /**
     * Decodes only {@code %2f}, {@code %5c} and {@code %2e} (case-insensitive).
     * A lone {@code %} such as in "100%" is preserved, and no other escape is
     * interpreted.
     */
    private static String decodePercent(String value) {
        int firstPercent = value.indexOf('%');
        if (firstPercent < 0) {
            return value;
        }
        StringBuilder decoded = new StringBuilder(value.length());
        int index = 0;
        while (index < value.length()) {
            char current = value.charAt(index);
            if (current == '%' && index + 2 < value.length()) {
                int high = Character.digit(value.charAt(index + 1), 16);
                int low = Character.digit(value.charAt(index + 2), 16);
                if (high >= 0 && low >= 0) {
                    int codePoint = (high << 4) | low;
                    if (codePoint == '/' || codePoint == '\\') {
                        decoded.append('/');
                        index += 3;
                        continue;
                    }
                    if (codePoint == '.') {
                        decoded.append('.');
                        index += 3;
                        continue;
                    }
                }
            }
            decoded.append(current);
            index++;
        }
        return decoded.toString();
    }

    private static final class RedactionState {

        private boolean changed;
    }
}
