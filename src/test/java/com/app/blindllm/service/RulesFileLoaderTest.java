package com.app.blindllm.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RulesFileLoaderTest {

    @TempDir
    Path tempDir;

    @Test
    void parsesCommentsBlankLinesDefaultsAndExplicitReplacements() throws IOException {
        Path file = write("""
                # a comment

                Иван Петров
                secret@example.com = {{EMAIL_CUSTOM}}
                Мария Сидорова
                """);

        List<ReplacementRule> rules = RulesFileLoader.load(file);

        assertThat(rules).containsExactly(
                new ReplacementRule(1, "Иван Петров", "{{REPLACED_1}}"),
                new ReplacementRule(2, "secret@example.com", "{{EMAIL_CUSTOM}}"),
                new ReplacementRule(3, "Мария Сидорова", "{{REPLACED_3}}")
        );
    }

    @Test
    void rejectsDuplicateSources() throws IOException {
        Path file = write("""
                Иван Петров
                Иван Петров
                """);

        assertThatThrownBy(() -> RulesFileLoader.load(file))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("line 2")
                .hasMessageContaining("duplicates");
    }

    @Test
    void rejectsDuplicateReplacements() throws IOException {
        Path file = write("""
                one = {{CUSTOM}}
                two = {{CUSTOM}}
                """);

        assertThatThrownBy(() -> RulesFileLoader.load(file))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("line 2")
                .hasMessageContaining("duplicates");
    }

    @Test
    void rejectsReplacementThatIsAlsoASource() throws IOException {
        Path file = write("""
                one = two
                two
                """);

        assertThatThrownBy(() -> RulesFileLoader.load(file))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("replacement duplicates a source");
    }

    private Path write(String content) throws IOException {
        Path file = tempDir.resolve("rules.txt");
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }
}
