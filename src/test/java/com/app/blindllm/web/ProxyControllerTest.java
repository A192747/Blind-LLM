package com.app.blindllm.web;

import com.app.blindllm.service.AnonymizerService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class ProxyControllerTest {

    private static final String UPSTREAM = "https://upstream.test";
    private static final Path DATABASE = Path.of(
            System.getProperty("java.io.tmpdir"),
            "blind-llm-proxy-test-" + UUID.randomUUID() + ".db");

    private static final String UPSTREAM_RESPONSE = """
            {
              "id": "chatcmpl-test",
              "object": "chat.completion",
              "created": 1700000000,
              "model": "test-model",
              "choices": [
                {
                  "index": 0,
                  "message": {
                    "role": "assistant",
                    "content": "Your email is {{EMAIL_1}} and your name is {{PERSON_1}}."
                  },
                  "finish_reason": "stop"
                }
              ],
              "usage": {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15}
            }
            """;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + DATABASE);
        registry.add("anonymizer.upstream.base-url", () -> UPSTREAM);
        registry.add("anonymizer.upstream.api-key", () -> "config-key");
        // Startup check must not hit the network in tests; tests invoke refresh() explicitly.
        registry.add("anonymizer.startup-check.enabled", () -> false);
        registry.add("anonymizer.startup-check.timeout", () -> "0s");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AnonymizerService anonymizerService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private RestClient.Builder restClientBuilder;

    private MockRestServiceServer upstreamServer;

    @BeforeEach
    void resetState() {
        jdbcTemplate.update("DELETE FROM pii_mappings");
        anonymizerService.reloadRules();
        upstreamServer = MockRestServiceServer.bindTo(restClientBuilder).build();
    }

    @AfterAll
    static void deleteDatabase() throws IOException {
        Files.deleteIfExists(DATABASE);
    }

    @Test
    void sendsOnlyPlaceholdersUpstreamAndRestoresTheAnswer() throws Exception {
        upstreamServer.expect(requestTo(UPSTREAM + "/v1/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer client-token"))
                .andExpect(jsonPath("$.stream").value(false))
                .andExpect(jsonPath("$.messages[0].role").value("system"))
                .andExpect(jsonPath("$.messages[0].content", containsString("Preserve all placeholders")))
                .andExpect(jsonPath("$.messages[1].content", containsString("{{EMAIL_1}}")))
                .andExpect(jsonPath("$.messages[1].content", containsString("{{PERSON_1}}")))
                .andExpect(jsonPath("$.messages[1].content", not(containsString("secret@example.com"))))
                .andExpect(jsonPath("$.messages[1].content", not(containsString("Иван Петров"))))
                .andRespond(withSuccess(UPSTREAM_RESPONSE, MediaType.APPLICATION_JSON));

        String request = """
                {
                  "model": "test-model",
                  "stream": false,
                  "messages": [
                    {"role": "user", "content": "Contact secret@example.com and Иван Петров."}
                  ],
                  "temperature": 0.2
                }
                """;

        mockMvc.perform(post("/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer client-token")
                        .content(request))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(MockMvcResultMatchers.jsonPath("$.choices[0].message.content")
                        .value("Your email is secret@example.com and your name is Иван Петров."))
                .andExpect(MockMvcResultMatchers.jsonPath("$.usage.total_tokens").value(15));

        upstreamServer.verify();
    }

    @Test
    void convertsBufferedUpstreamAnswerToSseWhenClientRequestedStreaming() throws Exception {
        upstreamServer.expect(requestTo(UPSTREAM + "/v1/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.stream").value(false))
                .andExpect(jsonPath("$.stream_options").doesNotExist())
                .andExpect(jsonPath("$.messages[1].content", containsString("{{EMAIL_1}}")))
                .andExpect(jsonPath("$.messages[1].content", not(containsString("stream-secret@example.com"))))
                .andRespond(withSuccess("""
                        {
                          "id": "chatcmpl-stream",
                          "object": "chat.completion",
                          "created": 1700000001,
                          "model": "test-model",
                          "choices": [
                            {
                              "index": 0,
                              "message": {"role": "assistant", "content": "Email: {{EMAIL_1}}"},
                              "finish_reason": "stop"
                            }
                          ]
                        }
                        """, MediaType.APPLICATION_JSON));

        String request = """
                {
                  "model": "test-model",
                  "stream": true,
                  "stream_options": {"include_usage": true},
                  "messages": [
                    {"role": "user", "content": "stream-secret@example.com"}
                  ]
                }
                """;

        MvcResult result = mockMvc.perform(post("/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(content().string(containsString("data: ")))
                .andExpect(content().string(containsString("\"delta\"")))
                .andExpect(content().string(containsString("Email: stream-secret@example.com")))
                .andExpect(content().string(not(containsString("{{EMAIL_1}}"))))
                .andExpect(content().string(containsString("data: [DONE]")))
                .andReturn();

        String sse = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(sse)
                .contains("\"object\":\"chat.completion.chunk\"")
                .contains("\"finish_reason\":\"stop\"")
                .endsWith("data: [DONE]\n\n");
        upstreamServer.verify();
    }

    @Test
    void anonymizesTextPartsInsideContentArrays() throws Exception {
        upstreamServer.expect(requestTo(UPSTREAM + "/v1/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.messages[1].content[0].text", containsString("{{EMAIL_1}}")))
                .andExpect(jsonPath("$.messages[1].content[0].text", not(containsString("parts@example.com"))))
                .andExpect(jsonPath("$.messages[1].content[1].type").value("image_url"))
                .andRespond(withSuccess("""
                        {
                          "id": "chatcmpl-parts",
                          "object": "chat.completion",
                          "created": 1700000002,
                          "model": "test-model",
                          "choices": [
                            {
                              "index": 0,
                              "message": {
                                "role": "assistant",
                                "content": [{"type": "text", "text": "Address is {{EMAIL_1}}"}]
                              },
                              "finish_reason": "stop"
                            }
                          ]
                        }
                        """, MediaType.APPLICATION_JSON));

        String request = """
                {
                  "model": "test-model",
                  "messages": [
                    {"role": "user", "content": [
                      {"type": "text", "text": "Mail parts@example.com"},
                      {"type": "image_url", "image_url": {"url": "https://example.com/a.png"}}
                    ]}
                  ]
                }
                """;

        mockMvc.perform(post("/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.choices[0].message.content[0].text").value("Address is parts@example.com"));

        upstreamServer.verify();
    }

    @Test
    void forwardsModelsRequestAndUsesConfiguredApiKey() throws Exception {
        String modelsJson = """
                {"object":"list","data":[{"id":"test-model","object":"model"}]}
                """;
        upstreamServer.expect(requestTo(UPSTREAM + "/v1/models"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer config-key"))
                .andRespond(withSuccess(modelsJson, MediaType.APPLICATION_JSON));

        mockMvc.perform(get("/v1/models"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().json(modelsJson));

        upstreamServer.verify();
    }

    @Test
    void reportsProviderHealthAndAvailableModels() throws Exception {
        String modelsJson = """
                {
                  "object": "list",
                  "data": [
                    {"id": "gemini-2.5-flash", "object": "model"},
                    {"id": "gemini-2.5-pro", "object": "model"}
                  ]
                }
                """;
        upstreamServer.expect(requestTo(UPSTREAM + "/v1/models"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer config-key"))
                .andRespond(withSuccess(modelsJson, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/api/health/check"))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.status").value("UP"))
                .andExpect(MockMvcResultMatchers.jsonPath("$.credentialsConfigured").value(true))
                .andExpect(MockMvcResultMatchers.jsonPath("$.httpStatus").value(200))
                .andExpect(MockMvcResultMatchers.jsonPath("$.models[0]").value("gemini-2.5-flash"))
                .andExpect(MockMvcResultMatchers.jsonPath("$.models[1]").value("gemini-2.5-pro"));

        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.status").value("UP"))
                .andExpect(MockMvcResultMatchers.jsonPath("$.models.length()").value(2));

        mockMvc.perform(get("/api/models"))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$[0]").value("gemini-2.5-flash"))
                .andExpect(MockMvcResultMatchers.jsonPath("$[1]").value("gemini-2.5-pro"));

        upstreamServer.verify();
    }

    @Test
    void passesUpstreamErrorsThroughWithoutDeanonymizing() throws Exception {
        upstreamServer.expect(requestTo(UPSTREAM + "/v1/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("""
                                {"error":{"message":"rate limited","type":"rate_limit_error"}}
                                """));

        mockMvc.perform(post("/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"test-model","messages":[{"role":"user","content":"a@b.com"}]}
                                """))
                .andExpect(status().isTooManyRequests())
                .andExpect(MockMvcResultMatchers.jsonPath("$.error.message").value("rate limited"));

        upstreamServer.verify();
    }
}
