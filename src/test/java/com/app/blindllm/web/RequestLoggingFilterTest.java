package com.app.blindllm.web;

import com.app.blindllm.config.RequestLoggingProperties;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class RequestLoggingFilterTest {

    private static final String PATH = "/api.openai.com/v1/chat/completions";

    @Test
    void logsMethodPathStatusAndDurationWhenEnabled(CapturedOutput output) throws Exception {
        RequestLoggingFilter filter = filter(true);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", PATH);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chainCalled = new AtomicBoolean(false);

        filter.doFilter(request, response, (req, res) -> {
            chainCalled.set(true);
            ((HttpServletResponse) res).setStatus(201);
        });

        assertThat(chainCalled).isTrue();
        assertThat(output)
                .contains("HTTP POST " + PATH + " -> 201")
                .contains(" ms)")
                .doesNotContain("Edited");
    }

    @Test
    void appendsEditedMarkerWhenReplacementChangedTheRequest(CapturedOutput output) throws Exception {
        RequestLoggingFilter filter = filter(true);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", PATH);
        request.setAttribute(RequestLoggingFilter.EDITED_ATTRIBUTE, Boolean.TRUE);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {
        });

        assertThat(output)
                .contains("HTTP POST " + PATH + " -> 200")
                .contains(" ms) Edited");
    }

    @Test
    void doesNotLogRequestsWhenDisabled(CapturedOutput output) throws Exception {
        RequestLoggingFilter filter = filter(false);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", PATH);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chainCalled = new AtomicBoolean(false);

        filter.doFilter(request, response, (req, res) -> chainCalled.set(true));

        assertThat(chainCalled).isTrue();
        assertThat(output).doesNotContain("HTTP POST " + PATH);
    }

    private static RequestLoggingFilter filter(boolean enabled) {
        RequestLoggingProperties properties = new RequestLoggingProperties();
        properties.setEnabled(enabled);
        return new RequestLoggingFilter(properties);
    }
}
