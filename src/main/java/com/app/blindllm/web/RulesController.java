package com.app.blindllm.web;

import com.app.blindllm.service.ReplacementRule;
import com.app.blindllm.service.ReplacementService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Read-only view of the rules loaded from the external file at startup.
 * Rules cannot be changed through the API: the file is the single source of
 * truth and is read only once per process lifetime.
 */
@RestController
@RequestMapping("/api")
public class RulesController {

    private final ReplacementService replacementService;

    public RulesController(ReplacementService replacementService) {
        this.replacementService = replacementService;
    }

    @GetMapping("/rules")
    public List<ReplacementRule> rules() {
        return replacementService.rules();
    }
}
