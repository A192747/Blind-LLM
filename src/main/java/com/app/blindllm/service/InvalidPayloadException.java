package com.app.blindllm.service;

/**
 * Raised when a request body is declared as JSON but cannot be parsed.
 */
public class InvalidPayloadException extends RuntimeException {

    public InvalidPayloadException(String message) {
        super(message);
    }
}
