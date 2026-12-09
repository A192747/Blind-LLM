package com.app.blindllm.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for the external replacement-rules file.
 *
 * <p>The file is read once during application startup and never persisted in a
 * database. The path comes from {@code RULES_FILE_PATH} through
 * {@code rules.file-path} in {@code application.yml}.</p>
 */
@ConfigurationProperties(prefix = "rules")
public class RulesProperties {

    private String filePath;

    public String getFilePath() {
        return filePath;
    }

    public void setFilePath(String filePath) {
        this.filePath = filePath;
    }
}
