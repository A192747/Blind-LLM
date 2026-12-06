package com.app.blindllm.domain;

public record RegexRule(
        long id,
        String name,
        String placeholderPrefix,
        String pattern,
        boolean ignoreCase,
        int priority,
        boolean enabled,
        String source
) {
}
