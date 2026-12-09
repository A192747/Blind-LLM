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

class DeniedPathsFileLoaderTest {

    @TempDir
    Path tempDir;

    @Test
    void parsesCommentsBlankLinesFileAndDirectoryGlobs() throws IOException {
        Path file = write("\uFEFF# deny sensitive locations\n\n"
                + "**/secrets/**\n"
                + "**/.env\n"
                + "C:\\keys\\\n"
                + "/app/private/\n");

        List<DeniedPathRule> rules = DeniedPathsFileLoader.load(file, false);

        assertThat(rules).extracting(DeniedPathRule::pattern).containsExactly(
                "**/secrets/**",
                "**/.env",
                "C:/keys/**",
                "/app/private/**");
        assertThat(rules).extracting(DeniedPathRule::directory)
                .containsExactly(true, false, true, true);
    }

    @Test
    void rejectsDuplicatePatterns() throws IOException {
        Path file = write("""
                **/secrets/**
                **/secrets/**
                """);

        assertThatThrownBy(() -> DeniedPathsFileLoader.load(file, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("line 2")
                .hasMessageContaining("duplicates");
    }

    @Test
    void compilesGlobsOnceAndMatchesTheirCases() throws IOException {
        Path file = write("""
                **/secrets/**
                **/*.pem
                """);

        List<DeniedPathRule> rules = DeniedPathsFileLoader.load(file, true);

        assertThat(rules.get(0).matches("secrets")).isTrue();
        assertThat(rules.get(0).matches("/app/secrets/a.txt")).isTrue();
        assertThat(rules.get(0).matches("my_secrets/a.txt")).isFalse();
        assertThat(rules.get(0).matches("/APP/SECRETS/a.txt")).isFalse();
        assertThat(rules.get(1).matches("server.pem")).isTrue();
        assertThat(rules.get(1).matches("certs/server.pem")).isTrue();
        assertThat(rules.get(1).matches("server.pem.bak")).isFalse();
    }

    private Path write(String content) throws IOException {
        Path file = tempDir.resolve("denied-paths.txt");
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }
}
