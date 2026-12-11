package com.app.blindllm.web;

import com.app.blindllm.service.PathAccessGuard;
import com.app.blindllm.service.ReplacementService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Local management endpoints. They are intentionally separate from the
 * path-based provider routes: a target host must contain a dot, while
 * {@code /api/**} is reserved for this controller.
 */
@RestController
@RequestMapping("/api")
public class HealthController {

    private final ReplacementService replacementService;
    private final PathAccessGuard pathAccessGuard;

    public HealthController(ReplacementService replacementService, PathAccessGuard pathAccessGuard) {
        this.replacementService = replacementService;
        this.pathAccessGuard = pathAccessGuard;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "UP");
        body.put("rulesLoaded", replacementService.rules().size());
        body.put("rulesFile", replacementService.rulesFilePath());
        body.put("deniedPathRules", pathAccessGuard.rules().size());
        body.put("deniedPathsFile", pathAccessGuard.filePath());
        body.put("checkedAt", Instant.now().toString());
        return body;
    }

    @GetMapping("/version")
    public Map<String, String> version() {
        return Map.of("version", "blind-llm");
    }
}
