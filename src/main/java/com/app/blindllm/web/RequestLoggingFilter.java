package com.app.blindllm.web;

import com.app.blindllm.config.RequestLoggingProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Writes one safe access-log line per request when request logging is enabled.
 * Request/response bodies are never logged here, because incoming prompts can
 * contain PII.
 *
 * <p>The line gets an {@code Edited} suffix when the payload transformer changed
 * at least one text value in the request (a replacement rule matched).</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestLoggingFilter extends OncePerRequestFilter {

    /**
     * Request attribute set by the proxy after request anonymization. A Boolean
     * {@code true} means at least one replacement was applied.
     */
    public static final String EDITED_ATTRIBUTE =
            RequestLoggingFilter.class.getName() + ".edited";

    private static final Logger log = LoggerFactory.getLogger(RequestLoggingFilter.class);

    private final RequestLoggingProperties properties;

    public RequestLoggingFilter(RequestLoggingProperties properties) {
        this.properties = properties;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (!properties.isEnabled()) {
            filterChain.doFilter(request, response);
            return;
        }

        long startedAt = System.nanoTime();
        try {
            filterChain.doFilter(request, response);
        } finally {
            long durationMs = (System.nanoTime() - startedAt) / 1_000_000L;
            boolean edited = Boolean.TRUE.equals(request.getAttribute(EDITED_ATTRIBUTE));
            log.info("HTTP {} {} -> {} ({} ms){}",
                    request.getMethod(),
                    request.getRequestURI(),
                    response.getStatus(),
                    durationMs,
                    edited ? " Edited" : "");
        }
    }
}
