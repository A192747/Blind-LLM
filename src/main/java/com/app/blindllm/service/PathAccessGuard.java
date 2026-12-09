package com.app.blindllm.service;

import com.app.blindllm.config.DeniedPathsProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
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
 * Blocks LLM tool calls that reference files or directories forbidden by the
 * external UTF-8 rules file.
 *
 * <p>Only tool-call arguments in upstream responses are inspected. Request
 * bodies are not scanned: the client sends the whole conversation on every
 * turn, so a denied name merely mentioned in earlier tool output (for example
 * a directory listing) would otherwise reject every later request of that
 * session. Ordinary assistant text is not inspected either.</p>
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
 * <p>A bare value such as {@code {"directory": "secrets"}} is still blocked,
 * because the whole JSON value (or object key) consists of the directory name.
 * Keys are inspected as well: {@code {"files": {"/app/secrets/key": "..."}}}
 * is denied.</p>
 */
@Service
public class PathAccessGuard {

    private static final Logger log = LoggerFactory.getLogger(PathAccessGuard.class);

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
     * Checks only tool-call arguments in an LLM response. Ordinary assistant
     * text is not inspected, so the model may say it cannot access
     * {@code .env} without the proxy returning 403.
     */
    public void checkResponseToolCalls(JsonNode root) {
        if (rules.isEmpty() || !checkToolCalls || root == null || !root.isObject()) {
            return;
        }
        checkOpenAiChoices(root.path("choices"));
        checkAnthropicContent(root.path("content"));
        checkGeminiCandidates(root.path("candidates"));
        checkOpenAiOutput(root.path("output"));
    }

    private void checkJsonTree(JsonNode node) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isTextual()) {
            checkStructuredText(node.asText());
            return;
        }
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> entry : ((ObjectNode) node).properties()) {
                checkStructuredText(entry.getKey());
                checkJsonTree(entry.getValue());
            }
            return;
        }
        if (node.isArray()) {
            for (JsonNode child : node) {
                checkJsonTree(child);
            }
        }
    }

    /**
     * Checks one JSON value or object key. Tokens carry the usual text rules;
     * additionally the whole value may be exactly a denied path or directory
     * name. The whole-value check is what makes file paths with spaces work in
     * JSON, where quotes are no longer present after parsing.
     */
    private void checkStructuredText(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        checkPlainText(text);

        String whole = normalizePath(text.strip());
        if (whole.isEmpty()) {
            return;
        }
        DeniedPathRule rule = firstMatch(whole, true);
        if (rule != null) {
            throw denied(rule, "JSON value or key");
        }
    }

    private void checkPlainText(String text) {
        for (String rawToken : tokenize(text)) {
            if (rawToken.isEmpty()) {
                continue;
            }
            String token = normalizeToken(rawToken);
            if (token.isEmpty()) {
                continue;
            }
            boolean pathContext = token.indexOf('/') >= 0;
            DeniedPathRule rule = firstMatch(token, pathContext);
            if (rule != null) {
                throw denied(rule, pathContext ? "path token" : "file name token");
            }
        }
    }

    /**
     * Splits free-form text into path candidates. Whitespace and punctuation
     * separate tokens; {@code :} does not, so Windows drives survive. A
     * balanced pair of quotes keeps a path with spaces together, which makes
     * shell commands such as {@code cat "/opt/My App/secret.key"} detectable.
     */
    private static List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char closingQuote = 0;
        for (int index = 0; index < text.length(); index++) {
            char value = text.charAt(index);
            if (closingQuote != 0) {
                if (value == closingQuote) {
                    closingQuote = 0;
                } else {
                    current.append(value);
                }
                continue;
            }
            if (isQuote(value)) {
                char closing = closingQuote(value);
                if (hasClosingQuote(text, index + 1, closing)) {
                    closingQuote = closing;
                } else {
                    flush(tokens, current);
                }
                continue;
            }
            if (isTokenDelimiter(value)) {
                flush(tokens, current);
            } else {
                current.append(value);
            }
        }
        flush(tokens, current);
        return tokens;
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

    private static void flush(List<String> tokens, StringBuilder current) {
        if (!current.isEmpty()) {
            tokens.add(current.toString());
            current.setLength(0);
        }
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

    private void checkOpenAiChoices(JsonNode choices) {
        if (!choices.isArray()) {
            return;
        }
        for (JsonNode choice : choices) {
            checkOpenAiMessage(choice.path("message"));
            checkOpenAiMessage(choice.path("delta"));
        }
    }

    private void checkOpenAiMessage(JsonNode message) {
        if (!message.isObject()) {
            return;
        }
        JsonNode toolCalls = message.path("tool_calls");
        if (toolCalls.isArray()) {
            for (JsonNode call : toolCalls) {
                checkFunctionArguments(call.path("function"));
            }
        }
        checkFunctionArguments(message.path("function_call"));
    }

    private void checkFunctionArguments(JsonNode function) {
        if (function.isObject()) {
            checkArguments(function.path("arguments"));
        }
    }

    private void checkArguments(JsonNode arguments) {
        if (arguments.isMissingNode() || arguments.isNull()) {
            return;
        }
        if (arguments.isTextual()) {
            checkToolArgumentsText(arguments.asText());
            return;
        }
        checkJsonTree(arguments);
    }

    private void checkToolArgumentsText(String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        String trimmed = text.stripLeading();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            JsonNode parsed;
            try {
                parsed = jsonMapper.readTree(text);
            } catch (RuntimeException ignored) {
                // Not JSON: inspect the text as a shell command below.
                parsed = null;
            }
            if (parsed != null) {
                checkJsonTree(parsed);
                return;
            }
        }
        checkPlainText(text);
    }

    private void checkAnthropicContent(JsonNode content) {
        if (!content.isArray()) {
            return;
        }
        for (JsonNode item : content) {
            if (item.isObject() && "tool_use".equals(item.path("type").asText(""))) {
                checkJsonTree(item.path("input"));
            }
        }
    }

    private void checkGeminiCandidates(JsonNode candidates) {
        if (!candidates.isArray()) {
            return;
        }
        for (JsonNode candidate : candidates) {
            JsonNode parts = candidate.path("content").path("parts");
            if (!parts.isArray()) {
                continue;
            }
            for (JsonNode part : parts) {
                checkGeminiFunctionCall(part.path("functionCall"));
                checkGeminiFunctionCall(part.path("function_call"));
            }
        }
    }

    private void checkGeminiFunctionCall(JsonNode functionCall) {
        if (functionCall.isObject()) {
            checkJsonTree(functionCall.path("args"));
        }
    }

    private void checkOpenAiOutput(JsonNode output) {
        if (!output.isArray()) {
            return;
        }
        for (JsonNode item : output) {
            if (item.isObject() && "function_call".equals(item.path("type").asText(""))) {
                checkArguments(item.path("arguments"));
            }
        }
    }

    private static PathAccessDeniedException denied(DeniedPathRule rule, String context) {
        // Never log the candidate itself: it is exactly the sensitive path the
        // client tried to send.
        log.warn("Blocked payload: denied-path rule #{} matched a {} (path not logged)",
                rule.number(), context);
        return new PathAccessDeniedException();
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
}
