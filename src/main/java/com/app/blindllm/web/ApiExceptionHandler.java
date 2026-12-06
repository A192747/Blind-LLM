package com.app.blindllm.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;

@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(InvalidRuleException.class)
    public ResponseEntity<Map<String, Object>> invalidRule(InvalidRuleException exception) {
        return error(HttpStatus.BAD_REQUEST, "invalid_request_error", exception.getMessage());
    }

    @ExceptionHandler(InvalidRequestException.class)
    public ResponseEntity<Map<String, Object>> invalidRequest(InvalidRequestException exception) {
        return error(HttpStatus.BAD_REQUEST, "invalid_request_error", exception.getMessage());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> unreadableBody(HttpMessageNotReadableException exception) {
        return error(HttpStatus.BAD_REQUEST, "invalid_request_error", "Malformed JSON request body");
    }

    @ExceptionHandler(RuleConflictException.class)
    public ResponseEntity<Map<String, Object>> ruleConflict(RuleConflictException exception) {
        return error(HttpStatus.CONFLICT, "conflict_error", exception.getMessage());
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<Map<String, Object>> dataIntegrity(DataIntegrityViolationException exception) {
        log.warn("Database constraint violation: {}", exception.getMostSpecificCause().getMessage());
        return error(HttpStatus.CONFLICT, "conflict_error", "The resource already exists or violates a constraint");
    }

    @ExceptionHandler(RuleNotFoundException.class)
    public ResponseEntity<Map<String, Object>> ruleNotFound(RuleNotFoundException exception) {
        return error(HttpStatus.NOT_FOUND, "not_found_error", exception.getMessage());
    }

    @ExceptionHandler(RestClientException.class)
    public ResponseEntity<Map<String, Object>> upstreamFailure(RestClientException exception) {
        log.warn("Upstream request failed: {}", exception.getMessage());
        return error(HttpStatus.BAD_GATEWAY, "upstream_error", "Upstream LLM request failed");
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
