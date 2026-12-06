package com.app.blindllm.web;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Gemini's OpenAI-compatible /models response has no token limits, so the proxy
 * enriches them from the native models endpoint. OpenCode/OpenChamber uses
 * /api/show's context_length to decide when to auto-compact.
 */
@SpringBootTest
@AutoConfigureMockMvc
class GeminiModelMetadataTest {

    private static final String OPENAI_BASE = "https://generativelanguage.googleapis.com/v1beta/openai";
    private static final String NATIVE_MODELS = "https://generativelanguage.googleapis.com/v1beta/models?pageSize=1000";

    private static final Path DATABASE = Path.of(
            System.getProperty("java.io.tmpdir"),
            "blind-llm-gemini-metadata-test-" + UUID.randomUUID() + ".db");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private RestClient.Builder restClientBuilder;

    private MockRestServiceServer upstreamServer;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + DATABASE);
        registry.add("anonymizer.upstream.base-url", () -> OPENAI_BASE);
        registry.add("anonymizer.upstream.api-key", () -> "config-key");
        registry.add("anonymizer.startup-check.enabled", () -> false);
        registry.add("anonymizer.startup-check.timeout", () -> "0s");
    }

    @BeforeEach
    void reset() {
        upstreamServer = MockRestServiceServer.bindTo(restClientBuilder).build();
    }

    @AfterAll
    static void deleteDatabase() throws IOException {
        Files.deleteIfExists(DATABASE);
    }

    @Test
    void servesPerModelTokenLimitsFromGeminiMetadata() throws Exception {
        upstreamServer.expect(requestTo(OPENAI_BASE + "/models"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer config-key"))
                .andRespond(withSuccess("""
                        {"object":"list","data":[{"id":"models/gemini-3.1-flash-lite","object":"model"}]}
                        """, MediaType.APPLICATION_JSON));

        upstreamServer.expect(requestTo(NATIVE_MODELS))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("x-goog-api-key", "config-key"))
                .andRespond(withSuccess("""
                        {
                          "models": [
                            {
                              "name": "models/gemini-3.1-flash-lite",
                              "inputTokenLimit": 1048576,
                              "outputTokenLimit": 65536
                            }
                          ]
                        }
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/api/health/check"))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath(
                        "$.modelLimits['gemini-3.1-flash-lite'].contextLength").value(1048576))
                .andExpect(MockMvcResultMatchers.jsonPath(
                        "$.modelLimits['gemini-3.1-flash-lite'].maxOutputTokens").value(65536));

        mockMvc.perform(post("/api/show")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"models/gemini-3.1-flash-lite"}
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.model_info['general.context_length']")
                        .value(1048576))
                .andExpect(MockMvcResultMatchers.jsonPath("$.model_info['general.max_output_length']")
                        .value(65536));

        upstreamServer.verify();
    }

    @Test
    void fallsBackToConfiguredLimitsWhenProviderHasNoMetadata() throws Exception {
        upstreamServer.expect(requestTo(OPENAI_BASE + "/models"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"object":"list","data":[{"id":"models/unknown","object":"model"}]}
                        """, MediaType.APPLICATION_JSON));

        upstreamServer.expect(requestTo(NATIVE_MODELS))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"models":[]}
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/api/health/check"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/show")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"models/unknown"}
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.model_info['general.context_length']")
                        .value(200000))
                .andExpect(MockMvcResultMatchers.jsonPath("$.model_info['general.max_output_length']")
                        .value(32768));

        upstreamServer.verify();
    }
}
