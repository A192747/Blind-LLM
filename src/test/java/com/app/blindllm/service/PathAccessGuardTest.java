package com.app.blindllm.service;

import com.app.blindllm.config.DeniedPathsProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PathAccessGuardTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    @Test
    void blocksUnixPathsAndTraversal() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");

        assertDenied(guard, "/app/secrets/a.txt");
        assertDenied(guard, "please open ./src/../secrets/a.txt now");
        assertDenied(guard, "cat /app/secrets");
    }

    @Test
    void blocksWindowsPathsWithSingleAndDoubleBackslashes() throws IOException {
        PathAccessGuard guard = guard("C:/keys/**\n");

        assertDenied(guard, "C:\\keys\\a.pem");
        assertDenied(guard, "C:\\\\keys\\\\a.pem");
        assertDenied(guard, "type C:\\keys\\a.pem");
    }

    @Test
    void blocksJsonEscapedAndPercentEncodedPaths() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");

        assertDenied(guard, "\\/app\\/secrets\\/a.txt");
        assertDenied(guard, "%2e%2e%2fsecrets%2fa.txt");
        assertDenied(guard, "%2E%2E%5Csecrets%5Ca.txt");
    }

    @Test
    void allowsPlainWordsAndSimilarSegmentNames() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");

        assertAllowed(guard, "keep my secrets safe");
        assertAllowed(guard, "my_secrets/a.txt is allowed");
        assertAllowed(guard, "100% safe");
        assertAllowed(guard, "not_secrets/a.txt");
    }

    @Test
    void blocksBareDirectoryAsWholeValueButNotAsPlainText() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");

        assertAllowed(guard, "secrets");

        assertDenied(guard, "{\"directory\": \"secrets\"}");
    }

    @Test
    void blocksDeniedPathsUsedAsJsonObjectKeys() throws IOException {
        PathAccessGuard guard = guard("/app/private/**\n");

        assertDenied(guard, "{\"files\": {\"/app/private/key\": \"value\"}}");
    }

    @Test
    void blocksDeniedFileNameTokensAndFileGlobs() throws IOException {
        PathAccessGuard guard = guard("""
                **/.env
                **/.env.*
                **/*.pem
                **/id_rsa
                """);

        assertDenied(guard, "cat .env");
        assertDenied(guard, "read .env.local");
        assertDenied(guard, "server.pem");
        assertDenied(guard, "chmod 600 id_rsa");
        assertAllowed(guard, "server.pem.bak");
    }

    @Test
    void blocksExactFullFilePathsFromRules() throws IOException {
        PathAccessGuard guard = guard("""
                /opt/app/data/private.key
                C:/Users/Alice/.ssh/id_rsa
                """);

        assertDenied(guard, "/opt/app/data/private.key");
        assertDenied(guard, "cat /opt/app/data/private.key:12");
        assertDenied(guard, "C:\\Users\\Alice\\.ssh\\id_rsa");
        assertAllowed(guard, "/opt/app/data/private.key.backup");
        assertAllowed(guard, "/opt/app/data/other.key");
    }

    @Test
    void blocksFullFilePathWithSpacesInQuotesAndJsonValues() throws IOException {
        PathAccessGuard guard = guard("/opt/My App/secrets/private.key\n");

        assertDenied(guard, "read \"/opt/My App/secrets/private.key\" now");
        assertDenied(guard, "read '/opt/My App/secrets/private.key' now");
        assertDenied(guard, "{\"path\": \"/opt/My App/secrets/private.key\"}");
        assertAllowed(guard, "read /opt/My App/secrets/other.key");
    }

    @Test
    void matchesDirectoryItselfAndItsChildren() throws IOException {
        PathAccessGuard guard = guard("/app/private/**\n");

        assertDenied(guard, "/app/private");
        assertDenied(guard, "/app/private/key");
        assertDenied(guard, "app/private/key");
    }

    @Test
    void stripsTrailingSourceLineNumbersButKeepsWindowsDrivePrefixes() throws IOException {
        PathAccessGuard guard = guard("""
                **/secrets/**
                C:/keys/**
                """);

        assertDenied(guard, "/app/secrets/a.txt:42");
        assertDenied(guard, "C:/keys/a.pem:7");
        assertAllowed(guard, "C:/not-keys/a.pem");
    }

    @Test
    void accountsForCaseSensitivitySetting() throws IOException {
        PathAccessGuard sensitive = guard("**/secrets/**\n", true, true);
        PathAccessGuard insensitive = guard("**/secrets/**\n", false, true);

        assertAllowed(sensitive, "/APP/SECRETS/a.txt");
        assertDenied(sensitive, "/app/secrets/a.txt");

        assertDenied(insensitive, "/APP/SECRETS/a.txt");
        assertDenied(insensitive, "/app/secrets/a.txt");
    }

    @Test
    void normalizesPathsWithoutTheHostFileSystem() {
        assertThat(PathAccessGuard.normalizePath("src/../secrets/key.txt"))
                .isEqualTo("secrets/key.txt");
        assertThat(PathAccessGuard.normalizePath("./src/../secrets/key.txt"))
                .isEqualTo("secrets/key.txt");
        assertThat(PathAccessGuard.normalizePath("C:\\\\app\\\\secrets\\\\a.txt"))
                .isEqualTo("C:/app/secrets/a.txt");
        assertThat(PathAccessGuard.normalizePath("\\/app\\/secrets\\/a.txt"))
                .isEqualTo("/app/secrets/a.txt");
        assertThat(PathAccessGuard.normalizePath("%2e%2e%2fsecrets%2fa.txt"))
                .isEqualTo("secrets/a.txt");
        assertThat(PathAccessGuard.normalizePath("100%")).isEqualTo("100%");
        assertThat(PathAccessGuard.normalizePath("/app//secrets///a.txt"))
                .isEqualTo("/app/secrets/a.txt");
    }

    @Test
    void blocksOpenAiToolCallArguments() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");
        JsonNode response = JSON_MAPPER.readTree("""
                {"choices":[{"message":{"role":"assistant","tool_calls":[
                  {"id":"c1","type":"function","function":{
                    "name":"read_file","arguments":"{\\"path\\":\\"/app/secrets/a.txt\\"}"}}]}}]}
                """);

        assertThatThrownBy(() -> guard.checkResponseToolCalls(response))
                .isInstanceOf(PathAccessDeniedException.class);
    }

    @Test
    void blocksAnthropicToolUseInput() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");
        JsonNode response = JSON_MAPPER.readTree("""
                {"content":[{"type":"tool_use","id":"u1","name":"read_file",
                  "input":{"path":"/app/secrets/a.txt"}}]}
                """);

        assertThatThrownBy(() -> guard.checkResponseToolCalls(response))
                .isInstanceOf(PathAccessDeniedException.class);
    }

    @Test
    void blocksGeminiFunctionCallArgs() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");
        JsonNode response = JSON_MAPPER.readTree("""
                {"candidates":[{"content":{"parts":[
                  {"functionCall":{"name":"read_file","args":{"path":"/app/secrets/a.txt"}}}]}}]}
                """);

        assertThatThrownBy(() -> guard.checkResponseToolCalls(response))
                .isInstanceOf(PathAccessDeniedException.class);
    }

    @Test
    void blocksOpenAiResponsesApiFunctionCallArguments() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");
        JsonNode response = JSON_MAPPER.readTree("""
                {"output":[{"type":"function_call","name":"read_file",
                  "arguments":"{\\"path\\":\\"/app/secrets/a.txt\\"}"}]}
                """);

        assertThatThrownBy(() -> guard.checkResponseToolCalls(response))
                .isInstanceOf(PathAccessDeniedException.class);
    }

    @Test
    void allowsOrdinaryAssistantTextInResponses() throws IOException {
        PathAccessGuard guard = guard("**/.env\n");
        JsonNode openAi = JSON_MAPPER.readTree("""
                {"choices":[{"message":{"role":"assistant",
                  "content":"I cannot access .env or /app/secrets/key."}}]}
                """);
        JsonNode anthropic = JSON_MAPPER.readTree("""
                {"content":[{"type":"text","text":"I cannot access /app/secrets/key."}]}
                """);
        JsonNode gemini = JSON_MAPPER.readTree("""
                {"candidates":[{"content":{"parts":[
                  {"text":"I cannot access /app/secrets/key."}]}}]}
                """);

        assertThatCode(() -> guard.checkResponseToolCalls(openAi)).doesNotThrowAnyException();
        assertThatCode(() -> guard.checkResponseToolCalls(anthropic)).doesNotThrowAnyException();
        assertThatCode(() -> guard.checkResponseToolCalls(gemini)).doesNotThrowAnyException();
    }

    @Test
    void toolCallCheckCanBeDisabled() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n", false, false);
        JsonNode response = JSON_MAPPER.readTree("""
                {"choices":[{"message":{"tool_calls":[
                  {"function":{"arguments":"{\\"path\\":\\"/app/secrets/a.txt\\"}"}}]}}]}
                """);

        assertThatCode(() -> guard.checkResponseToolCalls(response)).doesNotThrowAnyException();
    }

    @Test
    void isDisabledWhenNoFileIsConfigured() {
        PathAccessGuard guard = new PathAccessGuard(new DeniedPathsProperties(), JSON_MAPPER);

        assertThat(guard.isEnabled()).isFalse();
        assertThatCode(() -> {
            checkText(guard, "/app/secrets/a.txt");
            checkText(guard, "{\"directory\": \"secrets\"}");
        }).doesNotThrowAnyException();
    }

    private PathAccessGuard guard(String deniedPaths) throws IOException {
        return guard(deniedPaths, false, true);
    }

    private PathAccessGuard guard(String deniedPaths, boolean caseSensitive, boolean checkToolCalls)
            throws IOException {
        Path file = tempDir.resolve("denied-paths.txt");
        Files.writeString(file, deniedPaths, StandardCharsets.UTF_8);
        DeniedPathsProperties properties = new DeniedPathsProperties();
        properties.setFilePath(file.toString());
        properties.setCaseSensitive(caseSensitive);
        properties.setCheckToolCalls(checkToolCalls);
        return new PathAccessGuard(properties, JSON_MAPPER);
    }

    private static void assertDenied(PathAccessGuard guard, String text) {
        assertThatThrownBy(() -> checkText(guard, text))
                .isInstanceOf(PathAccessDeniedException.class)
                .hasMessageNotContaining("/app/secrets")
                .hasMessageNotContaining("C:/keys");
    }

    private static void assertAllowed(PathAccessGuard guard, String text) {
        assertThatCode(() -> checkText(guard, text)).doesNotThrowAnyException();
    }

    /**
     * Feeds text through the production entry point: it is the argument of a
     * shell tool call in an OpenAI response.
     */
    private static void checkText(PathAccessGuard guard, String text) {
        ObjectNode function = JSON_MAPPER.createObjectNode();
        function.put("name", "shell");
        function.put("arguments", text);
        ObjectNode call = JSON_MAPPER.createObjectNode();
        call.put("type", "function");
        call.set("function", function);
        ObjectNode message = JSON_MAPPER.createObjectNode();
        message.set("tool_calls", JSON_MAPPER.createArrayNode().add(call));
        ObjectNode choice = JSON_MAPPER.createObjectNode();
        choice.set("message", message);
        ObjectNode response = JSON_MAPPER.createObjectNode();
        response.set("choices", JSON_MAPPER.createArrayNode().add(choice));
        guard.checkResponseToolCalls(response);
    }
}
