package com.app.blindllm.web;

import com.app.blindllm.service.ProviderHealth;
import com.app.blindllm.service.ProviderHealthService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api")
public class HealthController {

    private final ProviderHealthService providerHealthService;

    public HealthController(ProviderHealthService providerHealthService) {
        this.providerHealthService = providerHealthService;
    }

    /**
     * Last known provider health, populated at startup.
     */
    @GetMapping("/health")
    public ProviderHealth health() {
        return providerHealthService.current();
    }

    /**
     * Re-check the provider credentials and refresh the cached model list.
     */
    @PostMapping("/health/check")
    public ProviderHealth check() {
        return providerHealthService.refresh();
    }

    /**
     * Models discovered during the last provider check.
     */
    @GetMapping("/models")
    public List<String> models() {
        return providerHealthService.current().models();
    }
}
