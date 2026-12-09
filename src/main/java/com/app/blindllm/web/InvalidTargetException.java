package com.app.blindllm.web;

/**
 * Raised when the first path segment is not a usable target host.
 */
public class InvalidTargetException extends RuntimeException {

    public InvalidTargetException(String message) {
        super(message);
    }
}
