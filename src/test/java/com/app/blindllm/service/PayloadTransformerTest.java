package com.app.blindllm.service;

import com.app.blindllm.config.DeniedPathsProperties;
import com.app.blindllm.config.RulesProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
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
    void allowsConversationHistoryThatMentionsADeniedPath() throws IOException {
        PayloadTransformer transformer = transformerWithDeniedPaths("**/.env\n");
        byte[] request = """
                {"messages":[
                  {"role":"user","content":"list the files"},
                  {"role":"tool","content":"total 24\\n-rw-rw-r-- 1 fun fun 20 .env\\ntest.json"}
                ]}
                """.getBytes(StandardCharsets.UTF_8);

        PayloadTransformer.PreparedRequest result =
                transformer.anonymizeRequest(request, MediaType.APPLICATION_JSON);

        assertThat(new String(result.body(), StandardCharsets.UTF_8))
                .contains(".env")
                .contains("list the files");
    }

    @Test
    void allowsUserPromptThatMentionsADeniedPath() throws IOException {
        PayloadTransformer transformer = transformerWithDeniedPaths("**/secrets/**\n");

        assertThatCode(() -> transformer.anonymizeRequest("""
                        {"messages":[{"role":"user","content":"read /app/secrets/a.txt"}]}
                        """.getBytes(StandardCharsets.UTF_8),
                MediaType.APPLICATION_JSON))
                .doesNotThrowAnyException();
    }

    @Test
    void allowsDeniedPathInTextRequestBody() throws IOException {
        PayloadTransformer transformer = transformerWithDeniedPaths("**/.env\n");

        PayloadTransformer.PreparedRequest result = transformer.anonymizeRequest(
                "please read /app/.env".getBytes(StandardCharsets.UTF_8), MediaType.TEXT_PLAIN);

        assertThat(new String(result.body(), StandardCharsets.UTF_8))
                .isEqualTo("please read /app/.env");
    }

    @Test
    void invalidJsonStillProducesInvalidPayload() throws IOException {
        PayloadTransformer transformer = transformerWithDeniedPaths("**/secrets/**\n");

        assertThatThrownBy(() -> transformer.anonymizeRequest(
                "{\"path\":\"/app/secrets/a.txt\"".getBytes(StandardCharsets.UTF_8),
                MediaType.APPLICATION_JSON))
                .isInstanceOf(InvalidPayloadException.class)
                .isNotInstanceOf(PathAccessDeniedException.class);
    }

    @Test
    void blocksDeniedPathInToolCallArguments() throws IOException {
        PayloadTransformer transformer = transformerWithDeniedPaths("**/.env\n");

        assertThatThrownBy(() -> transformer.deanonymizeResponse("""
                        {"choices":[{"message":{"role":"assistant","tool_calls":[
                          {"id":"c1","type":"function","function":{
                            "name":"read_file","arguments":"{\\"path\\":\\".env\\"}"}}]}}]}
                        """.getBytes(StandardCharsets.UTF_8), MediaType.APPLICATION_JSON))
                .isInstanceOf(PathAccessDeniedException.class);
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
