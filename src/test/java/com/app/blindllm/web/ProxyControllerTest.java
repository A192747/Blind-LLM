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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.web.client.RestClient;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class ProxyControllerTest {

    private static final Path RULES = createRules();
    private static final Path DENIED_PATHS = createDeniedPaths();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("rules.file-path", RULES::toString);
        registry.add("denied-paths.file-path", DENIED_PATHS::toString);
        registry.add("denied-paths.case-sensitive", () -> "false");
        registry.add("denied-paths.check-tool-calls", () -> "true");
        registry.add("proxy.request-logging.enabled", () -> "true");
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
        Files.deleteIfExists(DENIED_PATHS);
    }

    @Test
    void accessLogMarksRequestsChangedByReplacementRules(CapturedOutput output) throws Exception {
        upstreamServer.expect(requestTo("https://api.openai.com/v1/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {"choices":[{"message":{"content":"ok"}}]}
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/api.openai.com/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer openai-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"gpt-4o-mini",
                                 "messages":[{"role":"user","content":"Иван Петров"}]}
                                """))
                .andExpect(status().isOk());

        assertThat(output)
                .contains("HTTP POST /api.openai.com/v1/chat/completions -> 200")
                .contains(" Edited")
                .doesNotContain("Incoming request");

        upstreamServer.verify();
    }

    @Test
    void routesOpenAiAndRestoresEveryReplacement() throws Exception {
        upstreamServer.expect(requestTo("https://api.openai.com/v1/chat/completions?trace=1"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer openai-key"))
                .andExpect(content().string(containsString("{{REPLACED_1}}")))
                .andExpect(content().string(containsString("{{REPLACED_2}}")))
                .andExpect(content().string(containsString("{{REPLACED_3}}")))
                .andExpect(content().string(not(containsString("Иван Петров"))))
                .andRespond(withSuccess("""
                        {
                          "choices": [
                            {
                              "message": {
                                "role": "assistant",
                                "content": "{{REPLACED_1}} и {{REPLACED_2}}, {{REPLACED_3}}"
                              }
                            }
                          ]
                        }
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/api.openai.com/v1/chat/completions")
                        .queryParam("trace", "1")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer openai-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "model": "gpt-4o-mini",
                                  "messages": [
                                    {"role": "user", "content": "Иван Петров и Мария Сидорова, secret@example.com"}
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.choices[0].message.content")
                        .value("Иван Петров и Мария Сидорова, secret@example.com"));

        upstreamServer.verify();
    }

    @Test
    void forwardsAnthropicHeadersAndRestoresNestedContent() throws Exception {
        upstreamServer.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-api-key", "anthropic-key"))
                .andExpect(header("anthropic-version", "2023-06-01"))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer client-token"))
                .andExpect(content().string(containsString("{{REPLACED_1}}")))
                .andExpect(content().string(not(containsString("Иван Петров"))))
                .andRespond(withSuccess("""
                        {
                          "type": "message",
                          "content": [
                            {"type": "text", "text": "{{REPLACED_1}} и {{REPLACED_2}}"}
                          ]
                        }
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/api.anthropic.com/v1/messages")
                        .header("x-api-key", "anthropic-key")
                        .header("anthropic-version", "2023-06-01")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer client-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "model": "claude-3-5-sonnet-latest",
                                  "max_tokens": 32,
                                  "messages": [
                                    {"role": "user", "content": "Иван Петров и Мария Сидорова"}
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.content[0].text")
                        .value("Иван Петров и Мария Сидорова"));

        upstreamServer.verify();
    }

    @Test
    void forwardsGeminiPathAndQueryWithAuthorization() throws Exception {
        upstreamServer.expect(requestTo(
                        "https://generativelanguage.googleapis.com/v1beta/models/"
                                + "gemini-2.5-flash:generateContent?key=gemini-key"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-goog-api-key", "gemini-header-key"))
                .andExpect(content().string(containsString("{{REPLACED_1}}")))
                .andRespond(withSuccess("""
                        {
                          "candidates": [
                            {
                              "content": {
                                "parts": [{"text": "{{REPLACED_1}} и {{REPLACED_2}}"}]
                              }
                            }
                          ]
                        }
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/generativelanguage.googleapis.com/v1beta/models/"
                        + "gemini-2.5-flash:generateContent")
                        .queryParam("key", "gemini-key")
                        .header("x-goog-api-key", "gemini-header-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "contents": [
                                    {"parts": [{"text": "Иван Петров и Мария Сидорова"}]}
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.candidates[0].content.parts[0].text")
                        .value("Иван Петров и Мария Сидорова"));

        upstreamServer.verify();
    }

    @Test
    void restoresSseFramesWithoutBreakingTheStream() throws Exception {
        String sse = """
                data: {"choices":[{"delta":{"content":"{{REPLACED_1}} и {{REPLACED_2}}"}}]}

                data: [DONE]

                """;
        upstreamServer.expect(requestTo("https://api.openai.com/v1/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(sse, MediaType.TEXT_EVENT_STREAM));

        MvcResult result = mockMvc.perform(post("/api.openai.com/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer openai-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "model": "gpt-4o-mini",
                                  "stream": true,
                                  "messages": [
                                    {"role": "user", "content": "Иван Петров и Мария Сидорова"}
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.content()
                        .contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn();

        String sseBody = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(sseBody)
                .contains("Иван Петров и Мария Сидорова")
                .contains("data: [DONE]")
                .doesNotContain("{{REPLACED_");

        upstreamServer.verify();
    }

    @Test
    void disablesUpstreamStreamingAndReturnsCompleteJson() throws Exception {
        upstreamServer.expect(requestTo("https://api.openai.com/v1/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("\"stream\":false")))
                .andExpect(content().string(not(containsString("\"stream\":true"))))
                .andExpect(content().string(not(containsString("stream_options"))))
                .andRespond(withSuccess("""
                        {"choices":[{"message":{"content":"{{REPLACED_1}} и {{REPLACED_2}}"}}]}
                        """, MediaType.APPLICATION_JSON));

        MvcResult result = mockMvc.perform(post("/api.openai.com/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer openai-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "model": "gpt-4o-mini",
                                  "stream": false,
                                  "messages": [
                                    {"role": "user", "content": "Иван Петров и Мария Сидорова"}
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.content()
                        .contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andReturn();

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body)
                .contains("\"message\"")
                .contains("Иван Петров")
                .contains("Мария Сидорова")
                .doesNotContain("data:")
                .doesNotContain("[DONE]")
                .doesNotContain("{{REPLACED_");

        upstreamServer.verify();
    }

    @Test
    void wrapsCompleteResponseInSingleSseEventForStreamingClients() throws Exception {
        upstreamServer.expect(requestTo("https://api.openai.com/v1/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("\"stream\":false")))
                .andExpect(content().string(not(containsString("\"stream\":true"))))
                .andExpect(content().string(not(containsString("stream_options"))))
                .andRespond(withSuccess("""
                        {
                          "id": "chatcmpl-1",
                          "model": "gpt-4o-mini",
                          "choices": [
                            {
                              "index": 0,
                              "message": {
                                "role": "assistant",
                                "content": "{{REPLACED_1}} и {{REPLACED_2}}"
                              },
                              "finish_reason": "stop"
                            }
                          ]
                        }
                        """, MediaType.APPLICATION_JSON));

        MvcResult result = mockMvc.perform(post("/api.openai.com/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer openai-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "model": "gpt-4o-mini",
                                  "stream": true,
                                  "stream_options": {"include_usage": true},
                                  "messages": [
                                    {"role": "user", "content": "Иван Петров и Мария Сидорова"}
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.content()
                        .contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn();

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body)
                .startsWith("data: ")
                .contains("\"delta\"")
                .contains("\"finish_reason\":\"stop\"")
                .contains("Иван Петров")
                .contains("Мария Сидорова")
                .contains("data: [DONE]")
                .doesNotContain("\"message\"")
                .doesNotContain("{{REPLACED_");

        upstreamServer.verify();
    }

    @Test
    void restoresToolCallsInSingleSseEvent() throws Exception {
        upstreamServer.expect(requestTo("https://api.openai.com/v1/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {
                          "id": "chatcmpl-2",
                          "model": "gemini",
                          "choices": [
                            {
                              "index": 0,
                              "message": {
                                "role": "assistant",
                                "tool_calls": [
                                  {
                                    "id": "call_1",
                                    "type": "function",
                                    "function": {
                                      "name": "read_file",
                                      "arguments": "{\\"path\\":\\"{{REPLACED_1}}\\"}"
                                    }
                                  }
                                ]
                              },
                              "finish_reason": "tool_calls"
                            }
                          ]
                        }
                        """, MediaType.APPLICATION_JSON));

        MvcResult result = mockMvc.perform(post("/api.openai.com/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer openai-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "model": "gemini",
                                  "stream": true,
                                  "messages": [
                                    {"role": "user", "content": "Иван Петров"}
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.content()
                        .contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn();

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body)
                .contains("\"tool_calls\"")
                .contains("\"index\":0")
                .contains("\"name\":\"read_file\"")
                .contains("Иван Петров")
                .contains("\"finish_reason\":\"tool_calls\"")
                .contains("data: [DONE]")
                .doesNotContain("{{REPLACED_");

        upstreamServer.verify();
    }

    @Test
    void decompressesGzipUpstreamResponseBeforeRestoring() throws Exception {
        byte[] json = """
                {"choices":[{"message":{"content":"{{REPLACED_1}}"}}]}
                """.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write(json);
        }

        upstreamServer.expect(requestTo("https://api.openai.com/v1/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(compressed.toByteArray(), MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.CONTENT_ENCODING, "gzip"));

        mockMvc.perform(post("/api.openai.com/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer openai-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"gpt-4o-mini","messages":[{"role":"user","content":"Иван Петров"}]}
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.choices[0].message.content")
                        .value("Иван Петров"));

        upstreamServer.verify();
    }

    @Test
    void dropsHttp2PseudoHeadersFromUpstreamResponse() throws Exception {
        upstreamServer.expect(requestTo(
                        "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {"id":"c1","model":"gemini","choices":[{"index":0,
                         "message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}
                        """, MediaType.APPLICATION_JSON)
                        // The JDK client exposes HTTP/2 pseudo-headers as response headers.
                        .header(":status", "200")
                        .header("alt-svc", "h3=\":443\""));

        MvcResult result = mockMvc.perform(post(
                                "/generativelanguage.googleapis.com/v1beta/openai/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"gemini","stream":true,
                                 "messages":[{"role":"user","content":"hi"}]}
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.content()
                        .contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn();

        assertThat(result.getResponse().getHeaderNames())
                .noneMatch(name -> name.startsWith(":"))
                .contains("alt-svc");
        assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .contains("\"content\":\"ok\"")
                .contains("data: [DONE]");

        upstreamServer.verify();
    }

    @Test
    void rejectsRequestsWithoutAValidTargetHost() throws Exception {
        mockMvc.perform(post("/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messages\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(MockMvcResultMatchers.jsonPath("$.error.type")
                        .value("invalid_request_error"));
    }

    @Test
    void servesOllamaTagsFromOpenAiCompatibleModelsEndpoint() throws Exception {
        upstreamServer.expect(requestTo(
                        "https://generativelanguage.googleapis.com/v1beta/openai/models"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer gemini-key"))
                .andRespond(withSuccess("""
                        {
                          "object": "list",
                          "data": [
                            {"id": "models/gemini-2.5-flash"},
                            {"id": "models/gemini-2.5-pro"}
                          ]
                        }
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(get("/generativelanguage.googleapis.com/v1beta/openai/api/tags")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer gemini-key"))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.models[0].name")
                        .value("gemini-2.5-flash"))
                .andExpect(MockMvcResultMatchers.jsonPath("$.models[1].name")
                        .value("gemini-2.5-pro"));

        upstreamServer.verify();
    }

    @Test
    void normalizesGeminiPathWhenClientUsesOnlyTheHostAsBaseUrl() throws Exception {
        upstreamServer.expect(requestTo(
                        "https://generativelanguage.googleapis.com/v1beta/openai/models"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"data":[{"id":"models/gemini-2.5-flash"}]}
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(get("/generativelanguage.googleapis.com/api/tags"))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.models[0].name")
                        .value("gemini-2.5-flash"));

        upstreamServer.verify();
    }

    @Test
    void normalizesGeminiChatCompletionsWhenClientOmitsThePrefix() throws Exception {
        upstreamServer.expect(requestTo(
                        "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer gemini-key"))
                .andRespond(withSuccess("""
                        {"choices":[{"message":{"content":"ok"}}]}
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/generativelanguage.googleapis.com/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer gemini-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"gemini-2.5-flash","messages":[{"role":"user","content":"test"}]}
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.choices[0].message.content")
                        .value("ok"));

        upstreamServer.verify();
    }

    @Test
    void normalizesOpenAiPathWhenClientOmitsTheVersion() throws Exception {
        upstreamServer.expect(requestTo("https://api.openai.com/v1/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer openai-key"))
                .andRespond(withSuccess("""
                        {"choices":[{"message":{"content":"ok"}}]}
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/api.openai.com/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer openai-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"gpt-4o-mini","messages":[{"role":"user","content":"test"}]}
                                """))
                .andExpect(status().isOk());

        upstreamServer.verify();
    }

    @Test
    void servesOllamaShowMetadataWithoutCallingUpstream() throws Exception {
        mockMvc.perform(post("/generativelanguage.googleapis.com/v1beta/openai/api/show")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"gemini-2.5-flash\"}"))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$['model_info']['general.name']")
                        .value("gemini-2.5-flash"))
                .andExpect(MockMvcResultMatchers.jsonPath("$['model_info']['general.context_length']")
                        .value(200000))
                .andExpect(MockMvcResultMatchers.jsonPath("$.capabilities[0]")
                        .value("completion"));

        upstreamServer.verify();
    }

    @Test
    void passesLocalOllamaTagsThroughInsteadOfIntercepting() throws Exception {
        upstreamServer.expect(requestTo("http://localhost:11434/api/tags"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"models":[{"name":"llama3"}]}
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(get("/localhost:11434/api/tags"))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.models[0].name")
                        .value("llama3"));

        upstreamServer.verify();
    }

    @Test
    void exposesOllamaVersionAndRunningEndpoints() throws Exception {
        mockMvc.perform(get("/generativelanguage.googleapis.com/v1beta/openai/api/version"))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.version").value("blind-llm"));

        mockMvc.perform(get("/generativelanguage.googleapis.com/v1beta/openai/api/ps"))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.models.length()").value(0));
    }

    @Test
    void exposesHealthAndLoadedRules() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.status").value("UP"))
                .andExpect(MockMvcResultMatchers.jsonPath("$.rulesLoaded").value(3));

        mockMvc.perform(get("/api/rules"))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.length()").value(3))
                .andExpect(MockMvcResultMatchers.jsonPath("$[0].replacement")
                        .value("{{REPLACED_1}}"));
    }

    @Test
    void redactsDeniedPathInRequestHistory() throws Exception {
        upstreamServer.expect(requestTo("https://api.openai.com/v1/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(not(containsString(".env"))))
                .andExpect(content().string(containsString("[REDACTED]")))
                .andExpect(content().string(containsString("test.json")))
                .andRespond(withSuccess("""
                        {"choices":[{"message":{"role":"assistant","content":"Three."}}]}
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/api.openai.com/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer openai-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"gpt-4o-mini",
                                 "messages":[
                                   {"role":"user","content":"list the files"},
                                   {"role":"tool","content":"total 24\\n-rw-rw-r-- 1 fun fun 20 .env\\ntest.json"}
                                 ]}
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.choices[0].message.content")
                        .value("Three."));

        upstreamServer.verify();
    }

    @Test
    void stillReturns400ForInvalidJson() throws Exception {
        mockMvc.perform(post("/api.openai.com/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"/app/secrets/a.txt\""))
                .andExpect(status().isBadRequest())
                .andExpect(MockMvcResultMatchers.jsonPath("$.error.type")
                        .value("invalid_request_error"));

        upstreamServer.verify();
    }

    @Test
    void removesDeniedToolCallFromOpenAiResponse() throws Exception {
        upstreamServer.expect(requestTo("https://api.openai.com/v1/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {
                          "id": "chatcmpl-3",
                          "choices": [
                            {
                              "index": 0,
                              "message": {
                                "role": "assistant",
                                "content": "Let me check.",
                                "tool_calls": [
                                  {
                                    "id": "call_1",
                                    "type": "function",
                                    "function": {
                                      "name": "read_file",
                                      "arguments": "{\\"path\\":\\"/app/secrets/a.txt\\"}"
                                    }
                                  }
                                ]
                              },
                              "finish_reason": "tool_calls"
                            }
                          ]
                        }
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/api.openai.com/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer openai-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"gpt-4o-mini",
                                 "messages":[{"role":"user","content":"hello"}]}
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.choices[0].message.content")
                        .value("Let me check."))
                .andExpect(MockMvcResultMatchers.jsonPath("$.choices[0].message.tool_calls")
                        .doesNotExist())
                .andExpect(MockMvcResultMatchers.jsonPath("$.choices[0].finish_reason")
                        .value("stop"));

        upstreamServer.verify();
    }

    @Test
    void removesDeniedToolUseFromAnthropicResponse() throws Exception {
        upstreamServer.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {
                          "type": "message",
                          "content": [
                            {
                              "type": "text",
                              "text": "Let me check."
                            },
                            {
                              "type": "tool_use",
                              "id": "toolu_1",
                              "name": "read_file",
                              "input": {"path": "/app/secrets/a.txt"}
                            }
                          ],
                          "stop_reason": "tool_use"
                        }
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/api.anthropic.com/v1/messages")
                        .header("x-api-key", "anthropic-key")
                        .header("anthropic-version", "2023-06-01")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"claude-3-5-sonnet-latest","max_tokens":32,
                                 "messages":[{"role":"user","content":"hello"}]}
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.content.length()").value(1))
                .andExpect(MockMvcResultMatchers.jsonPath("$.content[0].text")
                        .value("Let me check."))
                .andExpect(MockMvcResultMatchers.jsonPath("$.stop_reason")
                        .value("end_turn"));

        upstreamServer.verify();
    }

    @Test
    void removesDeniedFunctionCallFromGeminiResponse() throws Exception {
        upstreamServer.expect(requestTo(
                        "https://generativelanguage.googleapis.com/v1beta/models/"
                                + "gemini-2.5-flash:generateContent"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {
                          "candidates": [
                            {
                              "content": {
                                "parts": [
                                  {
                                    "text": "Let me check."
                                  },
                                  {
                                    "functionCall": {
                                      "name": "read_file",
                                      "args": {"path": "/app/secrets/a.txt"}
                                    }
                                  }
                                ]
                              }
                            }
                          ]
                        }
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/generativelanguage.googleapis.com/v1beta/models/"
                        + "gemini-2.5-flash:generateContent")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"contents":[{"parts":[{"text":"hello"}]}]}
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath(
                        "$.candidates[0].content.parts.length()").value(1))
                .andExpect(MockMvcResultMatchers.jsonPath(
                        "$.candidates[0].content.parts[0].text").value("Let me check."));

        upstreamServer.verify();
    }

    @Test
    void allowsAssistantTextThatMentionsADeniedPath() throws Exception {
        upstreamServer.expect(requestTo("https://api.openai.com/v1/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {"choices":[{"message":{"role":"assistant",
                          "content":"I cannot access /app/secrets/a.txt or .env."}}]}
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/api.openai.com/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer openai-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"gpt-4o-mini",
                                 "messages":[{"role":"user","content":"hello"}]}
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.choices[0].message.content")
                        .value("I cannot access /app/secrets/a.txt or .env."));

        upstreamServer.verify();
    }

    private static Path createRules() {
        try {
            Path file = Files.createTempFile("blind-llm-rules-", ".txt");
            Files.writeString(file, """
                    # proxy test rules
                    Иван Петров
                    Мария Сидорова
                    secret@example.com
                    """, StandardCharsets.UTF_8);
            return file;
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static Path createDeniedPaths() {
        try {
            Path file = Files.createTempFile("blind-llm-denied-", ".txt");
            Files.writeString(file, """
                    # proxy test denied paths
                    **/secrets/**
                    **/.env
                    **/*.pem
                    /app/private/**
                    C:/keys/**
                    """, StandardCharsets.UTF_8);
            return file;
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}
