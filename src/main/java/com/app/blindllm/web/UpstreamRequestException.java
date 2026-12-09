package com.app.blindllm.web;

/**
 * Raised when the target provider cannot be reached. The original exception is
 * deliberately not exposed because provider URLs can contain API keys in their
 * query string.
 */
public class UpstreamRequestException extends RuntimeException {

    public UpstreamRequestException() {
        super("Upstream request failed");
    }
}
