package com.app.blindllm.service;

import com.app.blindllm.config.DeniedPathsProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class PathAccessGuardTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    @Test
    void redactsUnixPathsAndTraversal() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");

        assertRedacted(guard, "/app/secrets/a.txt");
        assertRedacted(guard, "please open ./src/../secrets/a.txt now");
        assertRedacted(guard, "cat /app/secrets");
    }

    @Test
    void redactsWindowsPathsWithSingleAndDoubleBackslashes() throws IOException {
        PathAccessGuard guard = guard("C:/keys/**\n");

        assertRedacted(guard, "C:\\keys\\a.pem");
        assertRedacted(guard, "C:\\\\keys\\\\a.pem");
        assertRedacted(guard, "type C:\\keys\\a.pem");
    }

    @Test
    void redactsJsonEscapedAndPercentEncodedPaths() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");

        assertRedacted(guard, "\\/app\\/secrets\\/a.txt");
        assertRedacted(guard, "%2e%2e%2fsecrets%2fa.txt");
        assertRedacted(guard, "%2E%2E%5Csecrets%5Ca.txt");
    }

    @Test
    void leavesPlainWordsAndSimilarSegmentNames() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");

        assertAllowed(guard, "keep my secrets safe");
        assertAllowed(guard, "my_secrets/a.txt is allowed");
        assertAllowed(guard, "100% safe");
        assertAllowed(guard, "not_secrets/a.txt");
    }

    @Test
    void redactsBareDirectoryAsWholeJsonValueButNotAsPlainText() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");

        assertAllowed(guard, "secrets");

        JsonNode request = JSON_MAPPER.readTree("""
                {"messages":[{"content": "secrets", "name": "keep my secrets safe"}]}
                """);
        PathAccessGuard.RedactionResult result = guard.redactRequest(request);

        assertThat(result.changed()).isTrue();
        assertThat(result.node().path("messages").path(0).path("content").asText())
                .isEqualTo(PathAccessGuard.REDACTED);
        assertThat(result.node().path("messages").path(0).path("name").asText())
                .isEqualTo("keep my secrets safe");
    }

    @Test
    void redactsDeniedPathsUsedAsJsonObjectKeys() throws IOException {
        PathAccessGuard guard = guard("/app/private/**\n");
        JsonNode request = JSON_MAPPER.readTree("""
                {"messages":[{"role":"tool",
                  "content":{"files": {"/app/private/key": "value"}}}]}
                """);

        PathAccessGuard.RedactionResult result = guard.redactRequest(request);

        JsonNode files = result.node().path("messages").path(0).path("content").path("files");
        assertThat(result.changed()).isTrue();
        assertThat(files.has(PathAccessGuard.REDACTED)).isTrue();
        assertThat(files.has("/app/private/key")).isFalse();
    }

    @Test
    void redactsDeniedFileNameTokensAndFileGlobs() throws IOException {
        PathAccessGuard guard = guard("""
                **/.env
                **/.env.*
                **/*.pem
                **/id_rsa
                """);

        assertRedacted(guard, "cat .env");
        assertRedacted(guard, "read .env.local");
        assertRedacted(guard, "server.pem");
        assertRedacted(guard, "chmod 600 id_rsa");
        assertAllowed(guard, "server.pem.bak");
    }

    @Test
    void redactsExactFullFilePathsFromRules() throws IOException {
        PathAccessGuard guard = guard("""
                /opt/app/data/private.key
                C:/Users/Alice/.ssh/id_rsa
                """);

        assertRedacted(guard, "/opt/app/data/private.key");
        assertRedacted(guard, "cat /opt/app/data/private.key:12");
        assertRedacted(guard, "C:\\Users\\Alice\\.ssh\\id_rsa");
        assertAllowed(guard, "/opt/app/data/private.key.backup");
        assertAllowed(guard, "/opt/app/data/other.key");
    }

    @Test
    void redactsFullFilePathWithSpacesInQuotesAndJsonValues() throws IOException {
        PathAccessGuard guard = guard("/opt/My App/secrets/private.key\n");

        assertRedacted(guard, "read \"/opt/My App/secrets/private.key\" now");
        assertRedacted(guard, "read '/opt/My App/secrets/private.key' now");
        assertAllowed(guard, "read /opt/My App/secrets/other.key");

        JsonNode request = JSON_MAPPER.readTree("""
                {"messages":[{"content":{"path": "/opt/My App/secrets/private.key"}}]}
                """);
        PathAccessGuard.RedactionResult result = guard.redactRequest(request);

        assertThat(result.node().path("messages").path(0).path("content").path("path").asText())
                .isEqualTo(PathAccessGuard.REDACTED);
    }

    @Test
    void matchesDirectoryItselfAndItsChildren() throws IOException {
        PathAccessGuard guard = guard("/app/private/**\n");

        assertRedacted(guard, "/app/private");
        assertRedacted(guard, "/app/private/key");
        assertRedacted(guard, "app/private/key");
    }

    @Test
    void stripsTrailingSourceLineNumbersButKeepsWindowsDrivePrefixes() throws IOException {
        PathAccessGuard guard = guard("""
                **/secrets/**
                C:/keys/**
                """);

        assertRedacted(guard, "/app/secrets/a.txt:42");
        assertRedacted(guard, "C:/keys/a.pem:7");
        assertAllowed(guard, "C:/not-keys/a.pem");
    }

    @Test
    void accountsForCaseSensitivitySetting() throws IOException {
        PathAccessGuard sensitive = guard("**/secrets/**\n", true, true);
        PathAccessGuard insensitive = guard("**/secrets/**\n", false, true);

        assertAllowed(sensitive, "/APP/SECRETS/a.txt");
        assertRedacted(sensitive, "/app/secrets/a.txt");

        assertRedacted(insensitive, "/APP/SECRETS/a.txt");
        assertRedacted(insensitive, "/app/secrets/a.txt");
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
    void redactsOpenAiToolArgumentsStringAndKeepsInnerJsonValid() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");
        JsonNode request = JSON_MAPPER.readTree("""
                {"messages":[{"role":"assistant","tool_calls":[
                  {"id":"c1","type":"function","function":{
                    "name":"read_file","arguments":"{\\"path\\":\\"/app/secrets/a.txt\\"}"}}]}]}
                """);

        PathAccessGuard.RedactionResult result = guard.redactRequest(request);

        assertThat(result.changed()).isTrue();
        String arguments = result.node().path("messages").path(0)
                .path("tool_calls").path(0).path("function").path("arguments").asText();
        assertThat(arguments).doesNotContain("/app/secrets");
        assertThat(JSON_MAPPER.readTree(arguments).path("path").asText())
                .isEqualTo(PathAccessGuard.REDACTED);
    }

    @Test
    void redactsShellCommandToolArguments() throws IOException {
        PathAccessGuard guard = guard("**/.env\n");
        JsonNode request = JSON_MAPPER.readTree("""
                {"messages":[{"role":"assistant","tool_calls":[
                  {"id":"c1","type":"function","function":{
                    "name":"shell","arguments":"cat /app/.env"}}]}]}
                """);

        PathAccessGuard.RedactionResult result = guard.redactRequest(request);

        assertThat(result.node().path("messages").path(0)
                .path("tool_calls").path(0).path("function").path("arguments").asText())
                .isEqualTo("cat " + PathAccessGuard.REDACTED);
    }

    @Test
    void redactsNestedJsonInsideMessageContent() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");
        JsonNode request = JSON_MAPPER.readTree("""
                {"messages":[{"role":"tool",
                  "content":"{\\"path\\":\\"/app/secrets/a.txt\\"}"}]}
                """);

        PathAccessGuard.RedactionResult result = guard.redactRequest(request);

        String content = result.node().path("messages").path(0).path("content").asText();
        assertThat(content).doesNotContain("/app/secrets");
        assertThat(JSON_MAPPER.readTree(content).path("path").asText())
                .isEqualTo(PathAccessGuard.REDACTED);
    }

    @Test
    void leavesToolDefinitionsUntouched() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");
        JsonNode request = JSON_MAPPER.readTree("""
                {"messages":[{"role":"user","content":"hello"}],
                 "tools":[{"type":"function","function":{
                   "name":"list_secrets","parameters":{"type":"object","properties":{
                     "secrets":{"type":"array","items":{"type":"string"}}}}}}]}
                """);

        PathAccessGuard.RedactionResult result = guard.redactRequest(request);

        assertThat(result.changed()).isFalse();
        assertThat(result.node().path("tools").path(0).path("function")
                .path("parameters").path("properties").has("secrets")).isTrue();
    }

    @Test
    void leavesToolNamesAndIdsUntouched() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");
        JsonNode request = JSON_MAPPER.readTree("""
                {"messages":[{"role":"assistant","tool_calls":[
                  {"id":"call_secrets","type":"function","function":{
                    "name":"secrets","arguments":"{\\"path\\":\\"/app/public/a.txt\\"}"}}]}]}
                """);

        PathAccessGuard.RedactionResult result = guard.redactRequest(request);

        assertThat(result.changed()).isFalse();
        assertThat(result.node().path("messages").path(0).path("tool_calls").path(0)
                .path("id").asText()).isEqualTo("call_secrets");
        assertThat(result.node().path("messages").path(0).path("tool_calls").path(0)
                .path("function").path("name").asText()).isEqualTo("secrets");
    }

    @Test
    void redactsProviderConversationFields() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");

        JsonNode gemini = JSON_MAPPER.readTree("""
                {"systemInstruction":{"parts":[{"text":"read /app/secrets/a.txt"}]},
                 "contents":[{"parts":[{"text":"read /app/secrets/a.txt"}]}]}
                """);
        JsonNode responses = JSON_MAPPER.readTree("""
                {"instructions":"read /app/secrets/a.txt",
                 "input":[{"type":"function_call",
                   "arguments":"{\\"path\\":\\"/app/secrets/a.txt\\"}"}]}
                """);

        PathAccessGuard.RedactionResult geminiResult = guard.redactRequest(gemini);
        PathAccessGuard.RedactionResult responsesResult = guard.redactRequest(responses);

        assertThat(geminiResult.changed()).isTrue();
        assertThat(geminiResult.node().path("systemInstruction").path("parts")
                .path(0).path("text").asText()).isEqualTo("read " + PathAccessGuard.REDACTED);
        assertThat(geminiResult.node().path("contents").path(0).path("parts")
                .path(0).path("text").asText()).isEqualTo("read " + PathAccessGuard.REDACTED);
        assertThat(responsesResult.changed()).isTrue();
        assertThat(responsesResult.node().path("instructions").asText())
                .isEqualTo("read " + PathAccessGuard.REDACTED);
        assertThat(JSON_MAPPER.readTree(responsesResult.node().path("input").path(0)
                .path("arguments").asText()).path("path").asText())
                .isEqualTo(PathAccessGuard.REDACTED);
    }

    @Test
    void removesOpenAiToolCallArguments() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");
        JsonNode response = JSON_MAPPER.readTree("""
                {"choices":[{"message":{"role":"assistant","tool_calls":[
                  {"id":"c1","type":"function","function":{
                    "name":"read_file","arguments":"{\\"path\\":\\"/app/secrets/a.txt\\"}"}}]},
                  "finish_reason":"tool_calls"}]}
                """);

        guard.sanitizeResponseToolCalls(response);

        assertThat(response.path("choices").path(0).path("message")
                .path("tool_calls").isMissingNode()).isTrue();
        assertThat(response.path("choices").path(0).path("finish_reason").asText())
                .isEqualTo("stop");
    }

    @Test
    void removesOpenAiLegacyFunctionCall() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");
        JsonNode response = JSON_MAPPER.readTree("""
                {"choices":[{"message":{"role":"assistant",
                  "function_call":{"name":"read_file",
                    "arguments":"{\\"path\\":\\"/app/secrets/a.txt\\"}"}},
                  "finish_reason":"function_call"}]}
                """);

        guard.sanitizeResponseToolCalls(response);

        assertThat(response.path("choices").path(0).path("message")
                .path("function_call").isMissingNode()).isTrue();
        assertThat(response.path("choices").path(0).path("finish_reason").asText())
                .isEqualTo("stop");
    }

    @Test
    void removesAnthropicToolUseInput() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");
        JsonNode response = JSON_MAPPER.readTree("""
                {"content":[{"type":"tool_use","id":"u1","name":"read_file",
                  "input":{"path":"/app/secrets/a.txt"}}],
                 "stop_reason":"tool_use"}
                """);

        guard.sanitizeResponseToolCalls(response);

        assertThat(response.path("content").size()).isZero();
        assertThat(response.path("stop_reason").asText()).isEqualTo("end_turn");
    }

    @Test
    void keepsAllowedAnthropicToolUseWhenOneIsRemoved() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");
        JsonNode response = JSON_MAPPER.readTree("""
                {"content":[
                  {"type":"tool_use","id":"u1","name":"read_file",
                   "input":{"path":"/app/secrets/a.txt"}},
                  {"type":"tool_use","id":"u2","name":"read_file",
                   "input":{"path":"/app/public/a.txt"}}],
                 "stop_reason":"tool_use"}
                """);

        guard.sanitizeResponseToolCalls(response);

        assertThat(response.path("content").size()).isEqualTo(1);
        assertThat(response.path("content").path(0).path("id").asText())
                .isEqualTo("u2");
        assertThat(response.path("stop_reason").asText()).isEqualTo("tool_use");
    }

    @Test
    void removesGeminiFunctionCallArgs() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");
        JsonNode response = JSON_MAPPER.readTree("""
                {"candidates":[{"content":{"parts":[
                  {"functionCall":{"name":"read_file","args":{"path":"/app/secrets/a.txt"}}}]}}]}
                """);

        guard.sanitizeResponseToolCalls(response);

        assertThat(response.path("candidates").path(0).path("content")
                .path("parts").size()).isZero();
    }

    @Test
    void removesGeminiSnakeCaseFunctionCallArgs() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");
        JsonNode response = JSON_MAPPER.readTree("""
                {"candidates":[{"content":{"parts":[
                  {"function_call":{"name":"read_file",
                    "args":{"path":"/app/secrets/a.txt"}}}]}}]}
                """);

        guard.sanitizeResponseToolCalls(response);

        assertThat(response.path("candidates").path(0).path("content").path("parts")
                .size()).isZero();
    }

    @Test
    void removesOpenAiResponsesApiFunctionCallArguments() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");
        JsonNode response = JSON_MAPPER.readTree("""
                {"output":[{"type":"function_call","name":"read_file",
                  "arguments":"{\\"path\\":\\"/app/secrets/a.txt\\"}"}]}
                """);

        guard.sanitizeResponseToolCalls(response);

        assertThat(response.path("output").size()).isZero();
    }

    @Test
    void keepsAllowedToolCallsWhenOneIsRemoved() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n");
        JsonNode response = JSON_MAPPER.readTree("""
                {"choices":[{"message":{"role":"assistant","tool_calls":[
                  {"id":"c1","type":"function","function":{
                    "name":"read_file","arguments":"{\\"path\\":\\"/app/secrets/a.txt\\"}"}},
                  {"id":"c2","type":"function","function":{
                    "name":"read_file","arguments":"{\\"path\\":\\"/app/public/a.txt\\"}"}}]},
                  "finish_reason":"tool_calls"}]}
                """);

        guard.sanitizeResponseToolCalls(response);

        JsonNode toolCalls = response.path("choices").path(0).path("message")
                .path("tool_calls");
        assertThat(toolCalls.size()).isEqualTo(1);
        assertThat(toolCalls.path(0).path("id").asText()).isEqualTo("c2");
        assertThat(response.path("choices").path(0).path("finish_reason").asText())
                .isEqualTo("tool_calls");
    }

    @Test
    void keepsOrdinaryAssistantTextInResponses() throws IOException {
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

        guard.sanitizeResponseToolCalls(openAi);
        guard.sanitizeResponseToolCalls(anthropic);
        guard.sanitizeResponseToolCalls(gemini);

        assertThat(openAi.path("choices").path(0).path("message").path("content").asText())
                .isEqualTo("I cannot access .env or /app/secrets/key.");
        assertThat(anthropic.path("content").path(0).path("text").asText())
                .isEqualTo("I cannot access /app/secrets/key.");
        assertThat(gemini.path("candidates").path(0).path("content")
                .path("parts").path(0).path("text").asText())
                .isEqualTo("I cannot access /app/secrets/key.");
    }

    @Test
    void toolCallCheckCanBeDisabled() throws IOException {
        PathAccessGuard guard = guard("**/secrets/**\n", false, false);
        JsonNode response = JSON_MAPPER.readTree("""
                {"choices":[{"message":{"tool_calls":[
                  {"function":{"arguments":"{\\"path\\":\\"/app/secrets/a.txt\\"}"}}]}}]}
                """);

        guard.sanitizeResponseToolCalls(response);

        assertThat(response.path("choices").path(0).path("message")
                .path("tool_calls").size()).isEqualTo(1);
    }

    @Test
    void isDisabledWhenNoFileIsConfigured() throws IOException {
        PathAccessGuard guard = new PathAccessGuard(new DeniedPathsProperties(), JSON_MAPPER);
        JsonNode request = JSON_MAPPER.readTree("""
                {"messages":[{"content":"/app/secrets/a.txt"}]}
                """);

        assertThat(guard.isEnabled()).isFalse();
        assertThat(guard.redactRequest(request).changed()).isFalse();
        assertThat(guard.redactText("/app/secrets/a.txt"))
                .isEqualTo("/app/secrets/a.txt");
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

    private static void assertRedacted(PathAccessGuard guard, String text) {
        assertThat(guard.redactText(text))
                .as("redacting %s", text)
                .isNotEqualTo(text)
                .contains(PathAccessGuard.REDACTED);
    }

    private static void assertAllowed(PathAccessGuard guard, String text) {
        assertThat(guard.redactText(text))
                .as("leaving %s unchanged", text)
                .isEqualTo(text);
    }
}
