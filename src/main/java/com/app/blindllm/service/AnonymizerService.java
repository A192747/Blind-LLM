package com.app.blindllm.service;

import com.app.blindllm.config.AnonymizerProperties;
import com.app.blindllm.domain.RegexRule;
import com.app.blindllm.repository.MappingRepository;
import com.app.blindllm.repository.RuleRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

@Service
public class AnonymizerService {

    private static final Logger log = LoggerFactory.getLogger(AnonymizerService.class);

    /** Matches generated placeholders only: {{PREFIX_123}} */
    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\{\\{([A-Z0-9_]+)\\}\\}");

    private final RuleRepository ruleRepository;
    private final MappingRepository mappingRepository;
    private final AnonymizerProperties properties;

    private final AtomicReference<List<CompiledRule>> compiledRules = new AtomicReference<>(List.of());

    private final Map<MappingKey, String> mappingCache = new ConcurrentHashMap<>();
    private final Map<String, String> reverseMappingCache = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> sequenceByPrefix = new ConcurrentHashMap<>();
    private final Object stateLock = new Object();

    public AnonymizerService(RuleRepository ruleRepository,
                             MappingRepository mappingRepository,
                             AnonymizerProperties properties) {
        this.ruleRepository = ruleRepository;
        this.mappingRepository = mappingRepository;
        this.properties = properties;
    }

    /**
     * Recompiles enabled rules from the database and clears in-memory caches.
     * Called at startup and after every rule mutation through the REST API.
     */
    public void reloadRules() {
        List<CompiledRule> compiled = ruleRepository.findAll().stream()
                .filter(RegexRule::enabled)
                .map(this::compile)
                .sorted(Comparator.comparingInt(CompiledRule::priority).thenComparingLong(CompiledRule::id))
                .toList();

        synchronized (stateLock) {
            compiledRules.set(compiled);
            mappingCache.clear();
            reverseMappingCache.clear();
            sequenceByPrefix.clear();
        }
        log.info("Loaded {} enabled anonymization rule(s)", compiled.size());
    }

    public String anonymize(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }

        String result = text;
        for (CompiledRule rule : compiledRules.get()) {
            result = applyRule(result, rule);
        }

        if (properties.isDebugLogRaw()) {
            log.info("Raw prompt:\n{}", text);
            log.info("Anonymized prompt:\n{}", result);
        }
        return result;
    }

    public String deanonymize(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }

        Matcher matcher = PLACEHOLDER_PATTERN.matcher(text);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String placeholder = matcher.group();
            String original = reverseMappingCache.get(placeholder);
            if (original == null) {
                original = mappingRepository.findByPlaceholder(placeholder)
                        .map(mapping -> mapping.originalValue())
                        .orElse(null);
                if (original != null) {
                    reverseMappingCache.put(placeholder, original);
                }
            }
            matcher.appendReplacement(result,
                    Matcher.quoteReplacement(original != null ? original : placeholder));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    public Optional<String> findPlaceholder(String originalValue, String ruleName) {
        return mappingRepository.findPlaceholder(originalValue, ruleName);
    }

    private String applyRule(String text, CompiledRule rule) {
        boolean[] protectedCharacters = placeholderMask(text);
        Matcher matcher = rule.pattern().matcher(text);
        List<RuleMatch> matches = new ArrayList<>();

        while (matcher.find()) {
            int start = matcher.start();
            int end = matcher.end();
            if (start == end) {
                continue;
            }
            if (overlapsProtected(start, end, protectedCharacters)) {
                continue;
            }
            matches.add(new RuleMatch(start, end, matcher.group()));
        }

        if (matches.isEmpty()) {
            return text;
        }

        // Allocate placeholders left-to-right so numbering follows the text order,
        // then replace right-to-left so earlier offsets stay valid.
        List<String> placeholders = new ArrayList<>(matches.size());
        for (RuleMatch match : matches) {
            placeholders.add(getOrCreatePlaceholder(match.value(), rule.name(), rule.placeholderPrefix()));
        }

        StringBuilder result = new StringBuilder(text);
        for (int i = matches.size() - 1; i >= 0; i--) {
            RuleMatch match = matches.get(i);
            result.replace(match.start(), match.end(), placeholders.get(i));
        }
        return result.toString();
    }

    private String getOrCreatePlaceholder(String originalValue, String ruleName, String prefix) {
        MappingKey key = new MappingKey(originalValue, ruleName);
        String cached = mappingCache.get(key);
        if (cached != null) {
            return cached;
        }

        synchronized (stateLock) {
            cached = mappingCache.get(key);
            if (cached != null) {
                return cached;
            }

            Optional<String> existing = mappingRepository.findPlaceholder(originalValue, ruleName);
            if (existing.isPresent()) {
                cacheMapping(key, existing.get(), originalValue);
                return existing.get();
            }

            AtomicInteger sequence = sequenceByPrefix.computeIfAbsent(prefix,
                    value -> new AtomicInteger(maxSequence(value)));

            for (int attempt = 0; attempt < 10_000; attempt++) {
                int number = sequence.incrementAndGet();
                String placeholder = "{{" + prefix + "_" + number + "}}";
                try {
                    mappingRepository.insert(placeholder, originalValue, ruleName, Instant.now().toString());
                    cacheMapping(key, placeholder, originalValue);
                    return placeholder;
                } catch (DataIntegrityViolationException duplicate) {
                    // Another writer may have created the same original mapping or placeholder.
                    Optional<String> raced = mappingRepository.findPlaceholder(originalValue, ruleName);
                    if (raced.isPresent()) {
                        cacheMapping(key, raced.get(), originalValue);
                        return raced.get();
                    }
                }
            }
            throw new IllegalStateException("Unable to allocate a placeholder for rule " + ruleName);
        }
    }

    private void cacheMapping(MappingKey key, String placeholder, String originalValue) {
        mappingCache.put(key, placeholder);
        reverseMappingCache.put(placeholder, originalValue);
    }

    private int maxSequence(String prefix) {
        int max = 0;
        String start = "{{" + prefix + "_";
        for (String placeholder : mappingRepository.findPlaceholdersByPrefix(prefix)) {
            if (!placeholder.startsWith(start) || !placeholder.endsWith("}}")) {
                continue;
            }
            String number = placeholder.substring(start.length(), placeholder.length() - 2);
            try {
                max = Math.max(max, Integer.parseInt(number));
            } catch (NumberFormatException ignored) {
                // Not a generated placeholder, ignore.
            }
        }
        return max;
    }

    private static boolean[] placeholderMask(String text) {
        boolean[] mask = new boolean[text.length()];
        Matcher placeholderMatcher = PLACEHOLDER_PATTERN.matcher(text);
        while (placeholderMatcher.find()) {
            for (int i = placeholderMatcher.start(); i < placeholderMatcher.end(); i++) {
                mask[i] = true;
            }
        }
        return mask;
    }

    private static boolean overlapsProtected(int start, int end, boolean[] mask) {
        for (int i = start; i < end; i++) {
            if (mask[i]) {
                return true;
            }
        }
        return false;
    }

    private CompiledRule compile(RegexRule rule) {
        int flags = Pattern.UNICODE_CHARACTER_CLASS;
        if (rule.ignoreCase()) {
            flags |= Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
        }
        try {
            return new CompiledRule(
                    rule.id(),
                    rule.name(),
                    rule.placeholderPrefix(),
                    rule.priority(),
                    Pattern.compile(rule.pattern(), flags)
            );
        } catch (PatternSyntaxException e) {
            throw new IllegalStateException(
                    "Invalid regular expression for rule '" + rule.name() + "': " + e.getMessage(), e);
        }
    }

    private record CompiledRule(long id, String name, String placeholderPrefix, int priority, Pattern pattern) {
    }

    private record RuleMatch(int start, int end, String value) {
    }

    private record MappingKey(String originalValue, String ruleName) {
    }
}
