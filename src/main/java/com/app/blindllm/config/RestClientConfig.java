package com.app.blindllm.config;

import org.springframework.boot.restclient.autoconfigure.RestClientBuilderConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
public class RestClientConfig {

    /**
     * A single shared builder instance instead of Boot's prototype-scoped builder.
     * This keeps one HTTP client configuration for the whole application and makes
     * the outbound client easy to intercept with MockRestServiceServer in tests.
     */
    @Bean
    RestClient.Builder restClientBuilder(RestClientBuilderConfigurer configurer) {
        return configurer.configure(RestClient.builder());
    }
}
