package com.app.blindllm.domain;

public record PiiMapping(
        long id,
        String placeholder,
        String originalValue,
        String ruleName,
        String createdAt
) {
}
