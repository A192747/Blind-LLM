package com.app.blindllm.service;

import com.app.blindllm.repository.MappingRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class AnonymizerServiceTest {

    private static final Path DATABASE = Path.of(
            System.getProperty("java.io.tmpdir"),
            "blind-llm-anonymizer-test-" + UUID.randomUUID() + ".db");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + DATABASE);
        registry.add("anonymizer.startup-check.enabled", () -> false);
    }

    @Autowired
    private AnonymizerService anonymizerService;

    @Autowired
    private MappingRepository mappingRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void resetMappings() {
        jdbcTemplate.update("DELETE FROM pii_mappings");
        anonymizerService.reloadRules();
    }

    @AfterAll
    static void deleteDatabase() throws IOException {
        Files.deleteIfExists(DATABASE);
    }

    @Test
    void anonymizesSecretsAndRestoresThemExactly() {
        String original = """
                Иван Петров, карта 4111 1111 1111 1111, email ivan.petrov@example.com, тел. +7 999 123-45-67.
                """;

        String anonymized = anonymizerService.anonymize(original);

        assertThat(anonymized)
                .doesNotContain("Иван Петров")
                .doesNotContain("4111 1111 1111 1111")
                .doesNotContain("ivan.petrov@example.com")
                .doesNotContain("+7 999 123-45-67")
                .containsPattern("\\{\\{CARD_\\d+}}")
                .containsPattern("\\{\\{EMAIL_\\d+}}")
                .containsPattern("\\{\\{PHONE_\\d+}}")
                .containsPattern("\\{\\{PERSON_\\d+}}");

        assertThat(anonymizerService.deanonymize(anonymized)).isEqualTo(original);
        assertThat(mappingRepository.count()).isEqualTo(4);
    }

    @Test
    void anonymizesEveryMatchInOneText() {
        String original = "Первый: a@b.com. Второй: c@d.com. Третий: e@f.com.";

        String anonymized = anonymizerService.anonymize(original);

        assertThat(anonymized)
                .doesNotContain("a@b.com")
                .doesNotContain("c@d.com")
                .doesNotContain("e@f.com");
        assertThat(anonymized.split("\\{\\{EMAIL_", -1).length - 1).isEqualTo(3);
        assertThat(anonymizerService.deanonymize(anonymized)).isEqualTo(original);
    }

    @Test
    void anonymizesEveryOccurrenceOfTheSameValueInOneText() {
        String original = "a@b.com и снова a@b.com, ещё раз a@b.com.";

        String anonymized = anonymizerService.anonymize(original);

        assertThat(anonymized).doesNotContain("a@b.com");
        assertThat(anonymized.split("\\{\\{EMAIL_", -1).length - 1).isEqualTo(3);
        assertThat(anonymizerService.deanonymize(anonymized)).isEqualTo(original);
    }

    @Test
    void anonymizesMultipleValuesOfDifferentRulesInOneText() {
        String original = """
                Иван Петров, карта 4111 1111 1111 1111 и 5555 5555 5555 4444,
                email ivan@example.com и maria@example.com, тел. +7 999 123-45-67 и +7 999 765-43-21.
                Мария Сидорова.
                """;

        String anonymized = anonymizerService.anonymize(original);

        assertThat(anonymized.split("\\{\\{CARD_", -1).length - 1).isEqualTo(2);
        assertThat(anonymized.split("\\{\\{EMAIL_", -1).length - 1).isEqualTo(2);
        assertThat(anonymized.split("\\{\\{PHONE_", -1).length - 1).isEqualTo(2);
        assertThat(anonymized.split("\\{\\{PERSON_", -1).length - 1).isEqualTo(2);
        assertThat(anonymizerService.deanonymize(anonymized)).isEqualTo(original);
    }

    @Test
    void anonymizesBothPeopleInTheReportedSentence() {
        String original = "Иван Петров и Мария Сидорова ходят на танцы вместе по средам";

        String anonymized = anonymizerService.anonymize(original);

        assertThat(anonymized)
                .doesNotContain("Иван Петров")
                .doesNotContain("Мария Сидорова")
                .contains("{{PERSON_1}}")
                .contains("{{PERSON_2}}");
        assertThat(anonymizerService.deanonymize(anonymized)).isEqualTo(original);
    }

    @Test
    void anonymizesSidorovaSpellingVariantFromTheReportedText() {
        String original = "Иван Петров и Мария Сидророва ходят на танцы вместе по средам";

        String anonymized = anonymizerService.anonymize(original);

        assertThat(anonymized)
                .doesNotContain("Иван Петров")
                .doesNotContain("Мария Сидророва")
                .contains("{{PERSON_1}}")
                .contains("{{PERSON_2}}");
        assertThat(anonymizerService.deanonymize(anonymized)).isEqualTo(original);
    }

    @Test
    void restoresEveryPlaceholderInOneAnswer() {
        String original = "a@b.com, c@d.com, e@f.com";
        String anonymized = anonymizerService.anonymize(original);

        assertThat(anonymizerService.deanonymize(anonymized + " / " + anonymized))
                .isEqualTo(original + " / " + original);
    }

    @Test
    void reusesTheSamePlaceholderForRepeatedValues() {
        String first = anonymizerService.anonymize("Иван Петров пишет письмо.");
        String second = anonymizerService.anonymize("Ответ: снова Иван Петров.");

        String placeholder = extract(first, "\\{\\{PERSON_\\d+}}");
        assertThat(placeholder).isNotBlank();
        assertThat(first).contains(placeholder);
        assertThat(second).contains(placeholder);
        assertThat(mappingRepository.count()).isEqualTo(1);
    }

    @Test
    void neverRewritesAnExistingPlaceholder() {
        String input = "Keep {{CARD_1234567890123}} untouched and email a@b.com";

        String anonymized = anonymizerService.anonymize(input);

        assertThat(anonymized)
                .contains("{{CARD_1234567890123}}")
                .containsPattern("\\{\\{EMAIL_\\d+}}");
        assertThat(anonymizerService.deanonymize(anonymized))
                .isEqualTo("Keep {{CARD_1234567890123}} untouched and email a@b.com");
    }

    @Test
    void sharesSequenceAcrossRulesWithTheSamePrefix() {
        String anonymized = anonymizerService.anonymize("Иван Петров и Мария Сидорова");

        assertThat(anonymized)
                .containsPattern("\\{\\{PERSON_\\d+}}")
                .contains("{{PERSON_1}}")
                .contains("{{PERSON_2}}");
        assertThat(anonymizerService.deanonymize(anonymized)).isEqualTo("Иван Петров и Мария Сидорова");
    }

    @Test
    void leavesUnknownPlaceholdersUntouched() {
        String anonymized = anonymizerService.anonymize("secret@example.com");

        String restored = anonymizerService.deanonymize(anonymized + " {{UNKNOWN_42}}");

        assertThat(restored).isEqualTo("secret@example.com {{UNKNOWN_42}}");
    }

    @Test
    void usesUnicodeAwareCaseInsensitiveMatching() {
        String anonymized = anonymizerService.anonymize("иван петров");

        assertThat(anonymized).containsPattern("\\{\\{PERSON_\\d+}}");
        assertThat(anonymizerService.deanonymize(anonymized)).isEqualTo("иван петров");
    }

    private static String extract(String value, String regex) {
        Matcher matcher = Pattern.compile(regex).matcher(value);
        return matcher.find() ? matcher.group() : "";
    }
}
