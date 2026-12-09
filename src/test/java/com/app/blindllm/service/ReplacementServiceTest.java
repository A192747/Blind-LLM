package com.app.blindllm.service;

import com.app.blindllm.config.RulesProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReplacementServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void anonymizesEveryOccurrenceAndRestoresIt() throws IOException {
        ReplacementService service = service("""
                Иван Петров
                secret@example.com
                """);

        String original = "Иван Петров пишет на secret@example.com. Иван Петров снова пишет.";
        String anonymized = service.anonymize(original);

        assertThat(anonymized)
                .isEqualTo("{{REPLACED_1}} пишет на {{REPLACED_2}}. {{REPLACED_1}} снова пишет.");
        assertThat(service.deanonymize(anonymized)).isEqualTo(original);
    }

    @Test
    void restoresEveryPlaceholderInOneText() throws IOException {
        ReplacementService service = service("""
                a@b.com
                c@d.com
                e@f.com
                """);

        String original = "a@b.com, c@d.com, e@f.com";
        String anonymized = service.anonymize(original);

        assertThat(service.deanonymize(anonymized + " / " + anonymized))
                .isEqualTo(original + " / " + original);
    }

    @Test
    void protectsExistingPlaceholdersFromBeingRewritten() throws IOException {
        ReplacementService service = service("Иван Петров");

        String anonymized = service.anonymize("{{REPLACED_9}} и Иван Петров");

        assertThat(anonymized).isEqualTo("{{REPLACED_9}} и {{REPLACED_1}}");
    }

    @Test
    void prefersTheLongestSourceAtTheSamePosition() throws IOException {
        ReplacementService service = service("""
                Иван
                Иван Петров
                """);

        assertThat(service.anonymize("Иван Петров")).isEqualTo("{{REPLACED_2}}");
    }

    @Test
    void doesNotMatchInsideLargerWords() throws IOException {
        ReplacementService service = service("Иван");

        assertThat(service.anonymize("Иванов и Иван")).isEqualTo("Иванов и {{REPLACED_1}}");
    }

    @Test
    void supportsExplicitReplacements() throws IOException {
        ReplacementService service = service("+7 999 123-45-67 = {{PHONE_1}}");

        String original = "Телефон: +7 999 123-45-67";
        String anonymized = service.anonymize(original);

        assertThat(anonymized).isEqualTo("Телефон: {{PHONE_1}}");
        assertThat(service.deanonymize(anonymized)).isEqualTo(original);
    }

    @Test
    void failsWithAClearMessageWhenRulesPathIsUnset() {
        RulesProperties properties = new RulesProperties();

        assertThatThrownBy(() -> new ReplacementService(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RULES_FILE_PATH");
    }

    @Test
    void failsWithAClearMessageWhenRulesFileIsMissing() {
        RulesProperties properties = new RulesProperties();
        properties.setFilePath(tempDir.resolve("missing.txt").toString());

        assertThatThrownBy(() -> new ReplacementService(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Rules file not found");
    }

    private ReplacementService service(String content) throws IOException {
        Path file = tempDir.resolve("rules-" + UUID.randomUUID() + ".txt");
        Files.writeString(file, content, StandardCharsets.UTF_8);
        RulesProperties properties = new RulesProperties();
        properties.setFilePath(file.toString());
        return new ReplacementService(properties);
    }
}
