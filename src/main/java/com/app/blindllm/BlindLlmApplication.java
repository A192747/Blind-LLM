package com.app.blindllm;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class BlindLlmApplication {

    public static void main(String[] args) {
        SpringApplication.run(BlindLlmApplication.class, args);
    }
}
