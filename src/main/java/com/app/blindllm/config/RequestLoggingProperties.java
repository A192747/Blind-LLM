package com.app.blindllm.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Controls the per-request access log.
 *
 * <p>Enable it with {@code REQUEST_LOGGING_ENABLED=true} or the startup argument
 * {@code --proxy.request-logging.enabled=true}. The log never contains a request
 * body, headers, or the query string.</p>
 */
@ConfigurationProperties(prefix = "proxy.request-logging")
public class RequestLoggingProperties {

    private boolean enabled;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }
}
