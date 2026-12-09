package com.app.blindllm.service;

/**
 * Raised when a request or an LLM tool call references a path that is blocked
 * by the denied-paths rules.
 *
 * <p>The message is deliberately generic: the matched path must not leak into
 * logs or into the HTTP response.</p>
 */
public class PathAccessDeniedException extends RuntimeException {

    public PathAccessDeniedException() {
        super("The payload references a path that is not allowed by policy");
    }
}
