package com.app.blindllm.service;

import com.app.blindllm.config.AnonymizerProperties;
import com.app.blindllm.repository.RuleRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

@Service
public class RuleSyncService implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(RuleSyncService.class);
    private static final Pattern PREFIX_PATTERN = Pattern.compile("[A-Z][A-Z0-9_]*");

    private final AnonymizerProperties properties;
    private final RuleRepository ruleRepository;
    private final AnonymizerService anonymizerService;

    public RuleSyncService(AnonymizerProperties properties,
                           RuleRepository ruleRepository,
                           AnonymizerService anonymizerService) {
        this.properties = properties;
        this.ruleRepository = ruleRepository;
        this.anonymizerService = anonymizerService;
    }

    /**
     * Runs after all singletons (including the SQL schema initializer) are ready,
     * and before the web server starts accepting requests.
     */
    @Override
    public void afterSingletonsInstantiated() {
        sync();
        anonymizerService.reloadRules();
    }

    /**
     * Upserts rules declared in application.yml. API-created rules with other names are preserved.
     */
    public void sync() {
        Set<String> names = new HashSet<>();
        for (AnonymizerProperties.RuleDefinition rule : properties.getRules()) {
            validate(rule);
            if (!names.add(rule.getName())) {
                throw new IllegalStateException("Duplicate rule name in configuration: " + rule.getName());
            }
            ruleRepository.upsertConfigRule(
                    rule.getName(),
                    rule.getPlaceholderPrefix(),
                    rule.getPattern(),
                    rule.isIgnoreCase(),
                    rule.getPriority(),
                    rule.isEnabled()
            );
        }
        log.info("Synchronized {} rule(s) from configuration", properties.getRules().size());
    }

    private void validate(AnonymizerProperties.RuleDefinition rule) {
        if (rule.getName() == null || rule.getName().isBlank()) {
            throw new IllegalStateException("Configured rule has an empty name");
        }
        if (rule.getPlaceholderPrefix() == null
                || !PREFIX_PATTERN.matcher(rule.getPlaceholderPrefix()).matches()) {
            throw new IllegalStateException("Rule '" + rule.getName()
                    + "' has an invalid placeholderPrefix; expected [A-Z][A-Z0-9_]*");
        }
        if (rule.getPattern() == null || rule.getPattern().isBlank()) {
            throw new IllegalStateException("Rule '" + rule.getName() + "' has an empty pattern");
        }
        try {
            int flags = Pattern.UNICODE_CHARACTER_CLASS;
            if (rule.isIgnoreCase()) {
                flags |= Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
            }
            Pattern.compile(rule.getPattern(), flags);
        } catch (PatternSyntaxException e) {
            throw new IllegalStateException("Rule '" + rule.getName()
                    + "' has an invalid regular expression: " + e.getMessage(), e);
        }
    }
}
