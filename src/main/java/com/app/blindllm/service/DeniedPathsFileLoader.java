package com.app.blindllm.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Parses a UTF-8 denied-paths file.
 *
 * <p>Format:</p>
 * <ul>
 *   <li>One glob per active line.</li>
 *   <li>Blank lines and lines starting with {@code #} are ignored.</li>
 *   <li>Backslashes are treated as path separators, so Windows-style patterns
 *       are accepted.</li>
 *   <li>A pattern ending with {@code /**} (or a bare {@code /}) describes a
 *       directory; every other pattern describes a file.</li>
 * </ul>
 */
public final class DeniedPathsFileLoader {

    private DeniedPathsFileLoader() {
    }

    public static List<DeniedPathRule> load(Path path, boolean caseSensitive) throws IOException {
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        List<DeniedPathRule> rules = new ArrayList<>();
        Map<String, Integer> patternLines = new HashMap<>();

        for (int index = 0; index < lines.size(); index++) {
            String line = lines.get(index);
            if (index == 0 && !line.isEmpty() && line.charAt(0) == '\uFEFF') {
                line = line.substring(1);
            }
            line = line.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }

            String pattern = DeniedPathRule.normalizePattern(line);
            if (pattern.isEmpty()) {
                throw error(index, "pattern must not be empty");
            }
            Integer previousLine = patternLines.putIfAbsent(pattern, index + 1);
            if (previousLine != null) {
                throw error(index, "pattern duplicates line " + previousLine);
            }

            rules.add(new DeniedPathRule(
                    index + 1,
                    pattern,
                    pattern.endsWith("/**"),
                    DeniedPathRule.compileGlob(pattern, caseSensitive)));
        }

        return List.copyOf(rules);
    }

    private static IllegalStateException error(int zeroBasedLine, String message) {
        return new IllegalStateException(
                "Denied-paths file line " + (zeroBasedLine + 1) + ": " + message);
    }
}
