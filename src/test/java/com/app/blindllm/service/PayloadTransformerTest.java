package com.app.blindllm.service;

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

class PayloadTransformerTest {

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

    private PayloadTransformer transformer(String... rules) throws IOException {
        Path rulesFile = tempDir.resolve("rules.txt");
        Files.writeString(rulesFile, String.join("\n", rules) + "\n", StandardCharsets.UTF_8);
        RulesProperties properties = new RulesProperties();
        properties.setFilePath(rulesFile.toString());
        ReplacementService replacementService = new ReplacementService(properties);
        return new PayloadTransformer(JsonMapper.builder().build(), replacementService);
    }
}
