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
 * Parses a UTF-8 rules file.
 *
 * <p>Format:</p>
 * <ul>
 *   <li>One replacement per line.</li>
 *   <li>Blank lines and lines starting with {@code #} are ignored.</li>
 *   <li>The Nth active line gets the replacement {@code {{REPLACED_N}}}.</li>
 *   <li>An explicit replacement can be supplied after {@code " = "}:
 *       {@code source = replacement}.</li>
 * </ul>
 *
 * <p>Matching is literal and case-sensitive. Sources and replacements must be
 * unique, and a replacement must not also be a source because that would make
 * the reverse mapping ambiguous.</p>
 */
public final class RulesFileLoader {

    private static final String EXPLICIT_SEPARATOR = " = ";

    private RulesFileLoader() {
    }

    public static List<ReplacementRule> load(Path path) throws IOException {
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        List<ReplacementRule> rules = new ArrayList<>();
        Map<String, Integer> sourceLines = new HashMap<>();
        Map<String, Integer> replacementLines = new HashMap<>();

        int activeNumber = 0;
        for (int index = 0; index < lines.size(); index++) {
            String line = lines.get(index);
            if (index == 0 && !line.isEmpty() && line.charAt(0) == '\uFEFF') {
                line = line.substring(1);
            }
            line = line.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }

            activeNumber++;
            int separator = line.indexOf(EXPLICIT_SEPARATOR);
            String source;
            String replacement;
            if (separator < 0) {
                source = line;
                replacement = "{{REPLACED_" + activeNumber + "}}";
            } else {
                source = line.substring(0, separator).strip();
                replacement = line.substring(separator + EXPLICIT_SEPARATOR.length()).strip();
            }

            if (source.isEmpty()) {
                throw error(index, "source must not be empty");
            }
            if (replacement.isEmpty()) {
                throw error(index, "replacement must not be empty");
            }

            Integer previousSource = sourceLines.putIfAbsent(source, index + 1);
            if (previousSource != null) {
                throw error(index, "source duplicates line " + previousSource);
            }
            Integer previousReplacement = replacementLines.putIfAbsent(replacement, index + 1);
            if (previousReplacement != null) {
                throw error(index, "replacement duplicates line " + previousReplacement);
            }

            rules.add(new ReplacementRule(activeNumber, source, replacement));
        }

        for (ReplacementRule rule : rules) {
            Integer sourceLine = sourceLines.get(rule.replacement());
            if (sourceLine != null) {
                throw error(replacementLines.get(rule.replacement()) - 1,
                        "replacement duplicates a source on line " + sourceLine);
            }
        }

        return List.copyOf(rules);
    }

    private static IllegalStateException error(int zeroBasedLine, String message) {
        return new IllegalStateException("Rules file line " + (zeroBasedLine + 1) + ": " + message);
    }
}
