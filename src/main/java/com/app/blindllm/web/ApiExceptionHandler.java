package com.app.blindllm.web;

import com.app.blindllm.service.InvalidPayloadException;
import com.app.blindllm.service.PathAccessDeniedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(InvalidPayloadException.class)
    public ResponseEntity<Map<String, Object>> invalidPayload(InvalidPayloadException exception) {
        return error(HttpStatus.BAD_REQUEST, "invalid_request_error", exception.getMessage());
    }

    @ExceptionHandler(InvalidTargetException.class)
    public ResponseEntity<Map<String, Object>> invalidTarget(InvalidTargetException exception) {
        return error(HttpStatus.BAD_REQUEST, "invalid_request_error", exception.getMessage());
    }

    @ExceptionHandler(PathAccessDeniedException.class)
    public ResponseEntity<Map<String, Object>> pathAccessDenied(PathAccessDeniedException exception) {
        // The guard has already logged the rule number without the matched path.
        return error(HttpStatus.FORBIDDEN, "forbidden_error", exception.getMessage());
    }

    @ExceptionHandler(UpstreamRequestException.class)
    public ResponseEntity<Map<String, Object>> upstreamFailure(UpstreamRequestException exception) {
        log.warn("Upstream request failed");
        return error(HttpStatus.BAD_GATEWAY, "upstream_error", "Upstream LLM request failed");
    }

    @ExceptionHandler(RestClientException.class)
    public ResponseEntity<Map<String, Object>> restClientFailure(RestClientException exception) {
        // Never log the message: it can contain a provider URL with an API key in the query.
        log.warn("Upstream request failed ({})", exception.getClass().getSimpleName());
        return error(HttpStatus.BAD_GATEWAY, "upstream_error", "Upstream LLM request failed");
    }

    @ExceptionHandler(IOException.class)
    public ResponseEntity<Map<String, Object>> ioFailure(IOException exception) {
        log.warn("I/O failure while proxying ({})", exception.getClass().getSimpleName());
        return error(HttpStatus.BAD_GATEWAY, "proxy_error", "Could not complete the proxied request");
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> noResourceFound(NoResourceFoundException exception) {
        return error(HttpStatus.NOT_FOUND, "not_found_error",
                "No endpoint " + exception.getResourcePath());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> unexpected(Exception exception) {
        log.error("Unhandled request failure", exception);
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "Internal server error");
    }

    private ResponseEntity<Map<String, Object>> error(HttpStatus status, String type, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", message);
        error.put("type", type);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        return ResponseEntity.status(status).body(body);
    }
}
