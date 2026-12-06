package com.app.blindllm.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@ConfigurationProperties(prefix = "anonymizer")
public class AnonymizerProperties {

    /**
     * When true, a system message with placeholder-preservation instructions is added
     * to every outgoing chat completion request.
     */
    private boolean injectSystemInstruction = true;

    /**
     * When true, raw and anonymized prompts are written to the log. Keep false in normal use.
     */
    private boolean debugLogRaw = false;

    private final Upstream upstream = new Upstream();

    private final StartupCheck startupCheck = new StartupCheck();

    private final Ollama ollama = new Ollama();

    private List<RuleDefinition> rules = new ArrayList<>();

    public boolean isInjectSystemInstruction() {
        return injectSystemInstruction;
    }

    public void setInjectSystemInstruction(boolean injectSystemInstruction) {
        this.injectSystemInstruction = injectSystemInstruction;
    }

    public boolean isDebugLogRaw() {
        return debugLogRaw;
    }

    public void setDebugLogRaw(boolean debugLogRaw) {
        this.debugLogRaw = debugLogRaw;
    }

    public Upstream getUpstream() {
        return upstream;
    }

    public StartupCheck getStartupCheck() {
        return startupCheck;
    }

    public Ollama getOllama() {
        return ollama;
    }

    public List<RuleDefinition> getRules() {
        return rules;
    }

    public void setRules(List<RuleDefinition> rules) {
        this.rules = rules == null ? new ArrayList<>() : rules;
    }

    public static class Upstream {

        private String baseUrl = "https://api.openai.com";
        private String apiKey = "";

        /**
         * When true, a client's Authorization header overrides the configured
         * UPSTREAM_API_KEY. The default is false so local clients that send a
         * placeholder/dummy key (for example OpenChamber) cannot accidentally
         * replace the real provider credentials.
         */
        private boolean preferClientAuthorization = false;

        /**
         * Top-level request fields that must not be sent to the upstream provider.
         * Gemini's OpenAI-compatible endpoint rejects some OpenAI-only fields such as
         * {@code store}; dropping them keeps clients like OpenChamber working.
         */
        private List<String> dropRequestFields = new ArrayList<>(List.of("store"));

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public boolean isPreferClientAuthorization() {
            return preferClientAuthorization;
        }

        public void setPreferClientAuthorization(boolean preferClientAuthorization) {
            this.preferClientAuthorization = preferClientAuthorization;
        }

        public List<String> getDropRequestFields() {
            return dropRequestFields;
        }

        public void setDropRequestFields(List<String> dropRequestFields) {
            this.dropRequestFields = dropRequestFields == null ? new ArrayList<>() : dropRequestFields;
        }
    }

    public static class StartupCheck {

        /**
         * When true, the configured upstream credentials are checked once at startup
         * and the available models are written to the log.
         */
        private boolean enabled = true;

        /**
         * Connect/read timeout for the startup check. A slow provider must not block startup.
         */
        private Duration timeout = Duration.ofSeconds(10);

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Duration getTimeout() {
            return timeout;
        }

        public void setTimeout(Duration timeout) {
            this.timeout = timeout;
        }
    }

    /**
     * Metadata exposed through the Ollama-compatible /api/show endpoint.
     * OpenCode derives a model's context window from model_info.*.context_length;
     * an unrealistically small value makes it auto-compact before every request.
     */
    public static class Ollama {

        /**
         * Context window advertised for every model exposed by the proxy. Override it
         * with the real upstream limit (for example 1048576 for Gemini 2.5/3.x models).
         */
        private long contextLength = 200_000L;

        /**
         * Maximum output tokens advertised to the client.
         */
        private long maxOutputTokens = 32_768L;

        /**
         * Capabilities exposed through /api/show. OpenAI-compatible tool calling is
         * proxied, so "tools" is advertised by default.
         */
        private List<String> capabilities = new ArrayList<>(List.of("completion", "tools"));

        public long getContextLength() {
            return contextLength;
        }

        public void setContextLength(long contextLength) {
            this.contextLength = contextLength;
        }

        public long getMaxOutputTokens() {
            return maxOutputTokens;
        }

        public void setMaxOutputTokens(long maxOutputTokens) {
            this.maxOutputTokens = maxOutputTokens;
        }

        public List<String> getCapabilities() {
            return capabilities;
        }

        public void setCapabilities(List<String> capabilities) {
            this.capabilities = capabilities == null ? new ArrayList<>() : capabilities;
        }
    }

    public static class RuleDefinition {

        private String name;
        private String placeholderPrefix;
        private String pattern;
        private boolean ignoreCase = false;
        private int priority = 100;
        private boolean enabled = true;

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getPlaceholderPrefix() {
            return placeholderPrefix;
        }

        public void setPlaceholderPrefix(String placeholderPrefix) {
            this.placeholderPrefix = placeholderPrefix;
        }

        public String getPattern() {
            return pattern;
        }

        public void setPattern(String pattern) {
            this.pattern = pattern;
        }

        public boolean isIgnoreCase() {
            return ignoreCase;
        }

        public void setIgnoreCase(boolean ignoreCase) {
            this.ignoreCase = ignoreCase;
        }

        public int getPriority() {
            return priority;
        }

        public void setPriority(int priority) {
            this.priority = priority;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }
}
