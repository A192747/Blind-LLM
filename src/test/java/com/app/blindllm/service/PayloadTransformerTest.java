package com.app.blindllm.service;

import com.app.blindllm.config.DeniedPathsProperties;
import com.app.blindllm.config.RulesProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PayloadTransformerTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    @Test
    void marksJsonRequestAsEditedWhenRuleMatches() throws IOException {
        PayloadTransformer transformer = transformer("Иван Петров");

        PayloadTransformer.PreparedRequest result = transformer.anonymizeRequest("""
                        {"model":"m","messages":[{"role":"user","content":"Иван Петров"}]}
                        """.getBytes(StandardCharsets.UTF_8),
                MediaType.APPLICATION_JSON);

        assertThat(result.edited()).isTrue();
        assertThat(new String(result.body(), StandardCharsets.UTF_8))
                .contains("{{REPLACED_1}}")
                .doesNotContain("Иван Петров");
    }

    @Test
    void doesNotMarkJsonRequestWhenNothingMatches() throws IOException {
        PayloadTransformer transformer = transformer("Иван Петров");

        PayloadTransformer.PreparedRequest result = transformer.anonymizeRequest("""
                        {"model":"m","messages":[{"role":"user","content":"hello"}]}
                        """.getBytes(StandardCharsets.UTF_8),
                MediaType.APPLICATION_JSON);

        assertThat(result.edited()).isFalse();
    }

    @Test
    void marksPlainTextRequestAsEditedWhenRuleMatches() throws IOException {
        PayloadTransformer transformer = transformer("Иван Петров");

        PayloadTransformer.PreparedRequest result = transformer.anonymizeRequest(
                "Иван Петров и hello".getBytes(StandardCharsets.UTF_8), MediaType.TEXT_PLAIN);

        assertThat(result.edited()).isTrue();
        assertThat(new String(result.body(), StandardCharsets.UTF_8))
                .isEqualTo("{{REPLACED_1}} и hello");
    }

    @Test
    void redactsConversationHistoryThatMentionsADeniedPath() throws IOException {
        PayloadTransformer transformer = transformerWithDeniedPaths("**/.env\n");
        byte[] request = """
                {"messages":[
                  {"role":"user","content":"list the files"},
                  {"role":"tool","content":"total 24\\n-rw-rw-r-- 1 fun fun 20 .env\\ntest.json"}
                ]}
                """.getBytes(StandardCharsets.UTF_8);

        PayloadTransformer.PreparedRequest result =
                transformer.anonymizeRequest(request, MediaType.APPLICATION_JSON);
        JsonNode body = JSON_MAPPER.readTree(result.body());

        assertThat(result.edited()).isTrue();
        assertThat(body.path("messages").path(0).path("content").asText())
                .isEqualTo("list the files");
        assertThat(body.path("messages").path(1).path("content").asText())
                .contains(PathAccessGuard.REDACTED)
                .contains("test.json")
                .doesNotContain(".env");
    }

    @Test
    void redactsUserPromptThatMentionsADeniedPath() throws IOException {
        PayloadTransformer transformer = transformerWithDeniedPaths("**/secrets/**\n");

        PayloadTransformer.PreparedRequest result = transformer.anonymizeRequest("""
                        {"messages":[{"role":"user","content":"read /app/secrets/a.txt"}]}
                        """.getBytes(StandardCharsets.UTF_8),
                MediaType.APPLICATION_JSON);
        JsonNode body = JSON_MAPPER.readTree(result.body());

        assertThat(body.path("messages").path(0).path("content").asText())
                .isEqualTo("read " + PathAccessGuard.REDACTED);
    }

    @Test
    void redactsDeniedPathInTextRequestBody() throws IOException {
        PayloadTransformer transformer = transformerWithDeniedPaths("**/.env\n");

        PayloadTransformer.PreparedRequest result = transformer.anonymizeRequest(
                "please read /app/.env".getBytes(StandardCharsets.UTF_8), MediaType.TEXT_PLAIN);

        assertThat(new String(result.body(), StandardCharsets.UTF_8))
                .isEqualTo("please read " + PathAccessGuard.REDACTED);
        assertThat(result.edited()).isTrue();
    }

    @Test
    void invalidJsonStillProducesInvalidPayload() throws IOException {
        PayloadTransformer transformer = transformerWithDeniedPaths("**/secrets/**\n");

        assertThatThrownBy(() -> transformer.anonymizeRequest(
                "{\"path\":\"/app/secrets/a.txt\"".getBytes(StandardCharsets.UTF_8),
                MediaType.APPLICATION_JSON))
                .isInstanceOf(InvalidPayloadException.class);
    }

    @Test
    void redactsDeniedToolCallArgumentsInRequestHistory() throws IOException {
        PayloadTransformer transformer = transformerWithDeniedPaths("**/secrets/**\n");
        byte[] request = """
                {"messages":[{"role":"assistant","tool_calls":[
                  {"id":"c1","type":"function","function":{
                    "name":"read_file","arguments":"{\\"path\\":\\"/app/secrets/a.txt\\"}"}}]}]}
                """.getBytes(StandardCharsets.UTF_8);

        PayloadTransformer.PreparedRequest result =
                transformer.anonymizeRequest(request, MediaType.APPLICATION_JSON);
        JsonNode body = JSON_MAPPER.readTree(result.body());

        String arguments = body.path("messages").path(0)
                .path("tool_calls").path(0).path("function").path("arguments").asText();
        assertThat(arguments).doesNotContain("/app/secrets");
        assertThat(JSON_MAPPER.readTree(arguments).path("path").asText())
                .isEqualTo(PathAccessGuard.REDACTED);
    }

    @Test
    void removesDeniedToolCallAndKeepsAssistantText() throws IOException {
        PayloadTransformer transformer = transformerWithDeniedPaths("**/secrets/**\n");
        byte[] response = """
                {"choices":[{"message":{"role":"assistant","content":"Let me check.",
                  "tool_calls":[{"id":"c1","type":"function","function":{
                    "name":"read_file","arguments":"{\\"path\\":\\"/app/secrets/a.txt\\"}"}}]},
                  "finish_reason":"tool_calls"}]}
                """.getBytes(StandardCharsets.UTF_8);

        byte[] restored = transformer.deanonymizeResponse(response, MediaType.APPLICATION_JSON);
        JsonNode body = JSON_MAPPER.readTree(restored);

        assertThat(new String(restored, StandardCharsets.UTF_8))
                .doesNotContain("/app/secrets");
        assertThat(body.path("choices").path(0).path("message").path("content").asText())
                .isEqualTo("Let me check.");
        assertThat(body.path("choices").path(0).path("message")
                .path("tool_calls").isMissingNode()).isTrue();
        assertThat(body.path("choices").path(0).path("finish_reason").asText())
                .isEqualTo("stop");
    }

    @Test
    void keepsAllowedToolCallInResponse() throws IOException {
        PayloadTransformer transformer = transformerWithDeniedPaths("**/secrets/**\n");
        byte[] response = """
                {"choices":[{"message":{"role":"assistant","tool_calls":[
                  {"id":"c1","type":"function","function":{
                    "name":"read_file","arguments":"{\\"path\\":\\"/app/public/a.txt\\"}"}}]},
                  "finish_reason":"tool_calls"}]}
                """.getBytes(StandardCharsets.UTF_8);

        byte[] restored = transformer.deanonymizeResponse(response, MediaType.APPLICATION_JSON);
        JsonNode body = JSON_MAPPER.readTree(restored);

        assertThat(body.path("choices").path(0).path("message")
                .path("tool_calls").size()).isEqualTo(1);
        assertThat(body.path("choices").path(0).path("finish_reason").asText())
                .isEqualTo("tool_calls");
    }

    @Test
    void removesDeniedAnthropicAndGeminiToolCalls() throws IOException {
        PayloadTransformer transformer = transformerWithDeniedPaths("**/secrets/**\n");
        byte[] anthropic = """
                {"content":[
                  {"type":"text","text":"Let me check."},
                  {"type":"tool_use","id":"u1","name":"read_file",
                   "input":{"path":"/app/secrets/a.txt"}}],
                 "stop_reason":"tool_use"}
                """.getBytes(StandardCharsets.UTF_8);
        byte[] gemini = """
                {"candidates":[{"content":{"parts":[
                  {"text":"Let me check."},
                  {"functionCall":{"name":"read_file","args":{"path":"/app/secrets/a.txt"}}}]}}]}
                """.getBytes(StandardCharsets.UTF_8);

        JsonNode anthropicBody = JSON_MAPPER.readTree(
                transformer.deanonymizeResponse(anthropic, MediaType.APPLICATION_JSON));
        JsonNode geminiBody = JSON_MAPPER.readTree(
                transformer.deanonymizeResponse(gemini, MediaType.APPLICATION_JSON));

        assertThat(anthropicBody.path("content").size()).isEqualTo(1);
        assertThat(anthropicBody.path("content").path(0).path("text").asText())
                .isEqualTo("Let me check.");
        assertThat(anthropicBody.path("stop_reason").asText()).isEqualTo("end_turn");
        assertThat(geminiBody.path("candidates").path(0).path("content")
                .path("parts").size()).isEqualTo(1);
        assertThat(geminiBody.path("candidates").path(0).path("content")
                .path("parts").path(0).path("text").asText()).isEqualTo("Let me check.");
    }

    @Test
    void removesDeniedToolCallFromSseFrame() throws IOException {
        PayloadTransformer transformer = transformerWithDeniedPaths("**/secrets/**\n");
        byte[] sse = ("""
                data: {"choices":[{"delta":{"tool_calls":[{"id":"c1","function":{"name":"read_file","arguments":"{\\"path\\":\\"/app/secrets/a.txt\\"}"}}]},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """).getBytes(StandardCharsets.UTF_8);

        byte[] restored = transformer.deanonymizeResponse(sse, MediaType.TEXT_EVENT_STREAM);
        String body = new String(restored, StandardCharsets.UTF_8);

        assertThat(body)
                .doesNotContain("/app/secrets")
                .contains("data: [DONE]");
        String frame = body.substring("data: ".length(), body.indexOf("\n\n"));
        JsonNode parsed = JSON_MAPPER.readTree(frame);
        assertThat(parsed.path("choices").path(0).path("delta")
                .path("tool_calls").isMissingNode()).isTrue();
        assertThat(parsed.path("choices").path(0).path("finish_reason").asText())
                .isEqualTo("stop");
    }

    @Test
    void restoresNdjsonFrames() throws IOException {
        PayloadTransformer transformer =
                transformerWithDeniedPaths("**/secrets/**\n", "Иван Петров");
        byte[] ndjson = ("""
                {"choices":[{"delta":{"content":"{{REPLACED_1}}"}}]}
                {"choices":[{"delta":{"content":"ok"}}]}
                """).getBytes(StandardCharsets.UTF_8);

        byte[] restored = transformer.deanonymizeResponse(ndjson, MediaType.parseMediaType(
                "application/x-ndjson"));
        JsonNode first = JSON_MAPPER.readTree(new String(restored, StandardCharsets.UTF_8)
                .lines().findFirst().orElseThrow());

        assertThat(first.path("choices").path(0).path("delta").path("content").asText())
                .isEqualTo("Иван Петров");
    }

    @Test
    void allowsAssistantTextThatMentionsADeniedFile() throws IOException {
        PayloadTransformer transformer = transformerWithDeniedPaths("**/.env\n");
        byte[] response = """
                {"choices":[{"message":{"role":"assistant",
                  "content":"I cannot access .env or /app/secrets/key."}}]}
                """.getBytes(StandardCharsets.UTF_8);

        byte[] restored = transformer.deanonymizeResponse(response, MediaType.APPLICATION_JSON);

        assertThat(new String(restored, StandardCharsets.UTF_8))
                .contains("I cannot access .env or /app/secrets/key.");
    }

    private PayloadTransformer transformer(String... rules) throws IOException {
        return transformerWithDeniedPaths("", rules);
    }

    private PayloadTransformer transformerWithDeniedPaths(String deniedPaths,
                                                          String... rules) throws IOException {
        Path rulesFile = tempDir.resolve("rules.txt");
        String ruleContent = rules.length == 0
                ? "dummy\n"
                : String.join("\n", rules) + "\n";
        Files.writeString(rulesFile, ruleContent, StandardCharsets.UTF_8);
        RulesProperties properties = new RulesProperties();
        properties.setFilePath(rulesFile.toString());
        ReplacementService replacementService = new ReplacementService(properties);

        DeniedPathsProperties deniedProperties = new DeniedPathsProperties();
        if (!deniedPaths.isEmpty()) {
            Path deniedPathsFile = tempDir.resolve("denied-paths.txt");
            Files.writeString(deniedPathsFile, deniedPaths, StandardCharsets.UTF_8);
            deniedProperties.setFilePath(deniedPathsFile.toString());
        }
        PathAccessGuard guard = new PathAccessGuard(deniedProperties, JSON_MAPPER);
        return new PayloadTransformer(JSON_MAPPER, replacementService, guard);
    }
}
