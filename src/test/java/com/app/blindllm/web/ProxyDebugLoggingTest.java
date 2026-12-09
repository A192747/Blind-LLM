package com.app.blindllm.web;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies the extended request logging that is active when
 * {@code com.app.blindllm} is set to DEBUG.
 */
@SpringBootTest(properties = "logging.level.com.app.blindllm=DEBUG")
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class ProxyDebugLoggingTest {

    private static final Path RULES = createRules();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("rules.file-path", RULES::toString);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private RestClient.Builder restClientBuilder;

    private MockRestServiceServer upstreamServer;

    @BeforeEach
    void setUp() {
        upstreamServer = MockRestServiceServer.bindTo(restClientBuilder).build();
    }

    @AfterAll
    static void deleteRules() throws IOException {
        Files.deleteIfExists(RULES);
    }

    @Test
    void logsOriginalIncomingAndAnonymizedOutgoingRequests(CapturedOutput output) throws Exception {
        upstreamServer.expect(requestTo("https://api.openai.com/v1/chat/completions?key=secret-key"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {"choices":[{"message":{"content":"ok"}}]}
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/api.openai.com/v1/chat/completions")
                        .queryParam("key", "secret-key")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer openai-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"gpt-4o-mini",
                                 "messages":[{"role":"user","content":"Иван Петров"}]}
                                """))
                .andExpect(status().isOk());

        assertThat(output)
                .contains("Incoming request POST /api.openai.com/v1/chat/completions"
                        + "?<redacted> contentType=application/json")
                .contains("Иван Петров")
                .contains("Outgoing request POST https://api.openai.com/v1/chat/completions"
                        + "?<redacted> contentType=application/json")
                .contains("{{REPLACED_1}}")
                // Header values and the query string may contain API keys.
                .doesNotContain("Bearer openai-key")
                .doesNotContain("secret-key");

        upstreamServer.verify();
    }

    private static Path createRules() {
        try {
            Path file = Files.createTempFile("blind-llm-debug-rules-", ".txt");
            Files.writeString(file, "Иван Петров\n", StandardCharsets.UTF_8);
            return file;
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}
