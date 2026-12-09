package com.app.blindllm.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for the external denied-paths file.
 *
 * <p>The file is read once during application startup and kept in memory. The
 * path comes from {@code DENIED_PATHS_FILE_PATH} through
 * {@code denied-paths.file-path} in {@code application.yml}. An empty path
 * disables the check.</p>
 */
@ConfigurationProperties(prefix = "denied-paths")
public class DeniedPathsProperties {

    private String filePath;

    /**
     * Whether glob matching distinguishes letter case. Disable it (the default)
     * for clients on Windows/macOS, whose file systems are usually
     * case-insensitive.
     */
    private boolean caseSensitive = false;

    /**
     * Whether tool calls in LLM responses are checked. Enabled by default so a
     * model cannot ask an agent to read or modify a denied path.
     */
    private boolean checkToolCalls = true;

    public String getFilePath() {
        return filePath;
    }

    public void setFilePath(String filePath) {
        this.filePath = filePath;
    }

    public boolean isCaseSensitive() {
        return caseSensitive;
    }

    public void setCaseSensitive(boolean caseSensitive) {
        this.caseSensitive = caseSensitive;
    }

    public boolean isCheckToolCalls() {
        return checkToolCalls;
    }

    public void setCheckToolCalls(boolean checkToolCalls) {
        this.checkToolCalls = checkToolCalls;
    }
}
