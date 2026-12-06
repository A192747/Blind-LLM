package com.app.blindllm.web;

import com.app.blindllm.domain.PiiMapping;
import com.app.blindllm.domain.RegexRule;
import com.app.blindllm.repository.MappingRepository;
import com.app.blindllm.repository.RuleRepository;
import com.app.blindllm.service.AnonymizerService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

@RestController
@RequestMapping("/api")
public class RulesController {

    private static final Pattern NAME_PATTERN = Pattern.compile("[A-Za-z0-9_]{1,100}");
    private static final Pattern PREFIX_PATTERN = Pattern.compile("[A-Z][A-Z0-9_]*");

    private final RuleRepository ruleRepository;
    private final MappingRepository mappingRepository;
    private final AnonymizerService anonymizerService;

    public RulesController(RuleRepository ruleRepository,
                           MappingRepository mappingRepository,
                           AnonymizerService anonymizerService) {
        this.ruleRepository = ruleRepository;
        this.mappingRepository = mappingRepository;
        this.anonymizerService = anonymizerService;
    }

    @GetMapping("/rules")
    public List<RegexRule> rules() {
        return ruleRepository.findAll();
    }

    @PostMapping("/rules")
    public ResponseEntity<RegexRule> createRule(@RequestBody RuleRequest request) {
        String name = request.name() == null ? "" : request.name().trim();
        String prefix = request.placeholderPrefix() == null ? "" : request.placeholderPrefix().trim();
        String pattern = request.pattern() == null ? "" : request.pattern();

        if (!NAME_PATTERN.matcher(name).matches()) {
            throw new InvalidRuleException("name must match [A-Za-z0-9_]{1,100}");
        }
        if (!PREFIX_PATTERN.matcher(prefix).matches()) {
            throw new InvalidRuleException("placeholderPrefix must match [A-Z][A-Z0-9_]*");
        }
        if (pattern.isBlank()) {
            throw new InvalidRuleException("pattern must not be empty");
        }

        boolean ignoreCase = Boolean.TRUE.equals(request.ignoreCase());
        int priority = request.priority() == null ? 100 : request.priority();
        boolean enabled = request.enabled() == null || request.enabled();

        try {
            int flags = Pattern.UNICODE_CHARACTER_CLASS;
            if (ignoreCase) {
                flags |= Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
            }
            Pattern.compile(pattern, flags);
        } catch (PatternSyntaxException e) {
            throw new InvalidRuleException("Invalid regular expression: " + e.getDescription()
                    + " at index " + e.getIndex());
        }

        if (ruleRepository.findByName(name).isPresent()) {
            throw new RuleConflictException("Rule with name '" + name + "' already exists");
        }

        ruleRepository.insertApiRule(name, prefix, pattern, ignoreCase, priority, enabled);
        anonymizerService.reloadRules();

        RegexRule created = ruleRepository.findByName(name)
                .orElseThrow(() -> new IllegalStateException("Rule was inserted but cannot be read back"));
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PatchMapping("/rules/{id}/toggle")
    public RegexRule toggleRule(@PathVariable long id) {
        RegexRule current = ruleRepository.findById(id).orElseThrow(() -> new RuleNotFoundException(id));
        ruleRepository.updateEnabled(id, !current.enabled());
        anonymizerService.reloadRules();
        return ruleRepository.findById(id).orElseThrow(() -> new RuleNotFoundException(id));
    }

    @DeleteMapping("/rules/{id}")
    public ResponseEntity<Void> deleteRule(@PathVariable long id) {
        if (!ruleRepository.deleteById(id)) {
            throw new RuleNotFoundException(id);
        }
        anonymizerService.reloadRules();
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/mappings")
    public List<PiiMapping> mappings() {
        return mappingRepository.findAll();
    }
}
