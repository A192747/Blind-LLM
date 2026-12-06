package com.app.blindllm.web;

public class RuleNotFoundException extends RuntimeException {

    public RuleNotFoundException(long id) {
        super("Rule with id " + id + " not found");
    }
}
