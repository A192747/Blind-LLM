package com.app.blindllm.web;

public record RuleRequest(
        String name,
        String placeholderPrefix,
        String pattern,
        Boolean ignoreCase,
        Integer priority,
        Boolean enabled
) {
}
