package com.app.blindllm.service;

import com.app.blindllm.config.AnonymizerProperties;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class UpstreamClientTest {

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    @Test
    void addsV1PrefixForOriginOnlyBaseUrl() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        UpstreamClient client = client(builder, "https://api.openai.com");

        server.expect(requestTo("https://api.openai.com/v1/models"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer test-key"))
                .andRespond(withSuccess("{\"data\":[]}", MediaType.APPLICATION_JSON));

        assertThat(client.models(null).status().is2xxSuccessful()).isTrue();
        server.verify();
    }

    @Test
    void keepsPathFromProviderBaseUrl() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        UpstreamClient client = client(builder, "https://generativelanguage.googleapis.com/v1beta/openai");

        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/openai/models"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer test-key"))
                .andRespond(withSuccess("{\"data\":[]}", MediaType.APPLICATION_JSON));

        assertThat(client.models(null).status().is2xxSuccessful()).isTrue();
        server.verify();
    }

    @Test
    void configuredKeyWinsOverClientPlaceholderByDefault() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        UpstreamClient client = client(builder, "https://api.openai.com");

        server.expect(requestTo("https://api.openai.com/v1/models"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer test-key"))
                .andRespond(withSuccess("{\"data\":[]}", MediaType.APPLICATION_JSON));

        assertThat(client.models("Bearer #dummy-openchamber-key").status().is2xxSuccessful()).isTrue();
        server.verify();
    }

    @Test
    void canPreferClientAuthorizationWhenConfigured() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        UpstreamClient client = client(builder, "https://api.openai.com", true);

        server.expect(requestTo("https://api.openai.com/v1/models"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer client-key"))
                .andRespond(withSuccess("{\"data\":[]}", MediaType.APPLICATION_JSON));

        assertThat(client.models("Bearer client-key").status().is2xxSuccessful()).isTrue();
        server.verify();
    }

    private UpstreamClient client(RestClient.Builder builder, String baseUrl) {
        return client(builder, baseUrl, false);
    }

    private UpstreamClient client(RestClient.Builder builder, String baseUrl, boolean preferClientAuthorization) {
        AnonymizerProperties properties = new AnonymizerProperties();
        properties.getUpstream().setBaseUrl(baseUrl);
        properties.getUpstream().setApiKey("test-key");
        properties.getUpstream().setPreferClientAuthorization(preferClientAuthorization);
        return new UpstreamClient(builder, properties, jsonMapper);
    }
}
