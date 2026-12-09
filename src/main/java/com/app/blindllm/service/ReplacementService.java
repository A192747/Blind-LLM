package com.app.blindllm.service;

import com.app.blindllm.config.RulesProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Loads replacement rules once at startup and applies them in memory.
 *
 * <p>Rules are never stored in a database. The same {@link ReplacementRule}
 * objects are used for both directions: request anonymization and response
 * restoration. Matching is literal, case-sensitive and prefers the longest
 * source/replacement at a given position so overlapping entries behave
 * predictably.</p>
 */
@Service
public class ReplacementService {

    private static final Logger log = LoggerFactory.getLogger(ReplacementService.class);

    /** Protects already generated placeholders such as {{REPLACED_1}} in input text. */
    private static final Pattern EXISTING_PLACEHOLDER = Pattern.compile("\\{\\{[^{}]*}}");

    private final List<ReplacementRule> rules;
    private final String rulesFilePath;
    private final Pattern anonymizePattern;
    private final Map<String, String> replacementBySource;
    private final Pattern deanonymizePattern;
    private final Map<String, String> sourceByReplacement;

    public ReplacementService(RulesProperties properties) {
        String configuredPath = properties.getFilePath();
        if (configuredPath == null || configuredPath.isBlank()) {
            throw new IllegalStateException(
                    "RULES_FILE_PATH is not set. Point it to a UTF-8 rules file (see rules.example.txt).");
        }

        Path path = Path.of(configuredPath.strip()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(path)) {
            throw new IllegalStateException(
                    "Rules file not found: " + path + " (from RULES_FILE_PATH).");
        }

        List<ReplacementRule> loaded;
        try {
            loaded = RulesFileLoader.load(path);
        } catch (IOException exception) {
            throw new IllegalStateException(
                    "Cannot read rules file " + path + ": " + exception.getMessage(), exception);
        }
        if (loaded.isEmpty()) {
            throw new IllegalStateException(
                    "Rules file " + path + " contains no active rules.");
        }

        this.rules = List.copyOf(loaded);
        this.rulesFilePath = path.toString();
        this.replacementBySource = rules.stream().collect(Collectors.toMap(
                ReplacementRule::source,
                ReplacementRule::replacement,
                (first, second) -> first,
                LinkedHashMap::new));
        this.sourceByReplacement = rules.stream().collect(Collectors.toMap(
                ReplacementRule::replacement,
                ReplacementRule::source,
                (first, second) -> first,
                LinkedHashMap::new));
        this.anonymizePattern = compileAlternation(
                rules.stream().map(ReplacementRule::source).toList());
        this.deanonymizePattern = compileAlternation(
                rules.stream().map(ReplacementRule::replacement).toList());

        log.info("Loaded {} replacement rule(s) from {}", rules.size(), path);
    }

    public List<ReplacementRule> rules() {
        return rules;
    }

    public String rulesFilePath() {
        return rulesFilePath;
    }

    /**
     * Replaces every configured source in the text. Existing {@code {{...}}}
     * placeholders are left untouched, so replaying an already anonymized
     * conversation does not rewrite them.
     */
    public String anonymize(String text) {
        return replace(text, anonymizePattern, replacementBySource, true);
    }

    /**
     * Restores every configured replacement in the text, including default
     * {@code {{REPLACED_N}}} placeholders and explicit replacements.
     */
    public String deanonymize(String text) {
        return replace(text, deanonymizePattern, sourceByReplacement, false);
    }

    private String replace(String text,
                           Pattern pattern,
                           Map<String, String> mapping,
                           boolean protectPlaceholders) {
        if (text == null || text.isEmpty()) {
            return text;
        }

        boolean[] protectedCharacters = protectPlaceholders ? placeholderMask(text) : null;
        Matcher matcher = pattern.matcher(text);
        StringBuilder result = new StringBuilder(text.length());
        int copiedUntil = 0;
        boolean replaced = false;

        while (matcher.find()) {
            if (matcher.start() == matcher.end()) {
                continue;
            }
            if (protectedCharacters != null
                    && overlapsProtected(matcher.start(), matcher.end(), protectedCharacters)) {
                continue;
            }

            String replacement = mapping.get(matcher.group());
            if (replacement == null) {
                continue;
            }

            result.append(text, copiedUntil, matcher.start());
            result.append(replacement);
            copiedUntil = matcher.end();
            replaced = true;
        }

        if (!replaced) {
            return text;
        }
        result.append(text, copiedUntil, text.length());
        return result.toString();
    }

    private static Pattern compileAlternation(List<String> values) {
        String alternation = values.stream()
                .sorted(Comparator.comparingInt(String::length).reversed())
                .map(ReplacementService::quotedWithBoundaries)
                .collect(Collectors.joining("|"));
        return Pattern.compile(alternation, Pattern.UNICODE_CHARACTER_CLASS);
    }

    /**
     * Adds Unicode word boundaries when the value starts or ends with a word
     * character. Values such as {@code {{REPLACED_1}}} deliberately have no
     * boundaries so they are restored even when adjacent to other text.
     */
    private static String quotedWithBoundaries(String value) {
        int first = value.codePointAt(0);
        int last = value.codePointBefore(value.length());
        String start = isWordCharacter(first) ? "(?<![\\p{L}\\p{N}_])" : "";
        String end = isWordCharacter(last) ? "(?![\\p{L}\\p{N}_])" : "";
        return start + Pattern.quote(value) + end;
    }

    private static boolean isWordCharacter(int codePoint) {
        return Character.isLetterOrDigit(codePoint) || codePoint == '_';
    }

    private static boolean[] placeholderMask(String text) {
        boolean[] mask = new boolean[text.length()];
        Matcher matcher = EXISTING_PLACEHOLDER.matcher(text);
        while (matcher.find()) {
            for (int index = matcher.start(); index < matcher.end(); index++) {
                mask[index] = true;
            }
        }
        return mask;
    }

    private static boolean overlapsProtected(int start, int end, boolean[] mask) {
        for (int index = start; index < end; index++) {
            if (mask[index]) {
                return true;
            }
        }
        return false;
    }
}
