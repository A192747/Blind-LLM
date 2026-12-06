package com.app.blindllm.service;

import com.app.blindllm.config.AnonymizerProperties;
import com.app.blindllm.service.UpstreamClient.UpstreamResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ProviderHealthServiceTest {

    private final UpstreamClient upstreamClient = mock(UpstreamClient.class);
    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    @Test
    void reportsUpAndSortedModels() {
        AnonymizerProperties properties = properties("https://generativelanguage.googleapis.com/v1beta/openai", "test-key");
        when(upstreamClient.models(isNull(), any(Duration.class))).thenReturn(new UpstreamResponse(
                HttpStatus.OK,
                """
                        {"object":"list","data":[
                          {"id":"gemini-2.5-pro"},
                          {"id":"gemini-2.5-flash"}
                        ]}
                        """,
                MediaType.APPLICATION_JSON
        ));

        ProviderHealthService service = new ProviderHealthService(upstreamClient, properties, jsonMapper);
        ProviderHealth health = service.refresh();

        assertThat(health.status()).isEqualTo("UP");
        assertThat(health.baseUrl()).isEqualTo("https://generativelanguage.googleapis.com/v1beta/openai");
        assertThat(health.credentialsConfigured()).isTrue();
        assertThat(health.httpStatus()).isEqualTo(200);
        assertThat(health.models()).containsExactly("gemini-2.5-flash", "gemini-2.5-pro");
        assertThat(health.error()).isNull();
        assertThat(health.checkedAt()).isNotNull();
        verify(upstreamClient).models(null, properties.getStartupCheck().getTimeout());
    }

    @Test
    void reportsDownWhenCredentialsAreRejected() {
        AnonymizerProperties properties = properties("https://api.openai.com", "wrong-key");
        when(upstreamClient.models(isNull(), any(Duration.class))).thenReturn(new UpstreamResponse(
                HttpStatus.UNAUTHORIZED,
                """
                        {"error":{"message":"Incorrect API key provided"}}
                        """,
                MediaType.APPLICATION_JSON
        ));

        ProviderHealthService service = new ProviderHealthService(upstreamClient, properties, jsonMapper);
        ProviderHealth health = service.refresh();

        assertThat(health.status()).isEqualTo("DOWN");
        assertThat(health.httpStatus()).isEqualTo(401);
        assertThat(health.error()).contains("Incorrect API key provided");
        assertThat(health.models()).isEmpty();
    }

    @Test
    void reportsDownWhenProviderIsUnreachable() {
        AnonymizerProperties properties = properties("https://api.openai.com", "test-key");
        when(upstreamClient.models(isNull(), any(Duration.class)))
                .thenThrow(new ResourceAccessException("connection timed out"));

        ProviderHealthService service = new ProviderHealthService(upstreamClient, properties, jsonMapper);
        ProviderHealth health = service.refresh();

        assertThat(health.status()).isEqualTo("DOWN");
        assertThat(health.httpStatus()).isNull();
        assertThat(health.error()).contains("connection timed out");
        assertThat(health.models()).isEmpty();
    }

    @Test
    void marksHealthAsUnknownBeforeFirstCheck() {
        AnonymizerProperties properties = properties("https://api.openai.com", "");

        ProviderHealthService service = new ProviderHealthService(upstreamClient, properties, jsonMapper);
        ProviderHealth health = service.current();

        assertThat(health.status()).isEqualTo("UNKNOWN");
        assertThat(health.credentialsConfigured()).isFalse();
        assertThat(health.models()).isEmpty();
    }

    @Test
    void startupCheckCanBeDisabled() {
        AnonymizerProperties properties = properties("https://api.openai.com", "test-key");
        properties.getStartupCheck().setEnabled(false);

        ProviderHealthService service = new ProviderHealthService(upstreamClient, properties, jsonMapper);
        service.checkOnStartup();

        verifyNoInteractions(upstreamClient);
    }

    private static AnonymizerProperties properties(String baseUrl, String apiKey) {
        AnonymizerProperties properties = new AnonymizerProperties();
        properties.getUpstream().setBaseUrl(baseUrl);
        properties.getUpstream().setApiKey(apiKey);
        return properties;
    }
}
