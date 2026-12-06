package com.app.blindllm.repository;

import com.app.blindllm.domain.PiiMapping;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public class MappingRepository {

    private static final RowMapper<PiiMapping> ROW_MAPPER = (rs, rowNum) -> new PiiMapping(
            rs.getLong("id"),
            rs.getString("placeholder"),
            rs.getString("original_value"),
            rs.getString("rule_name"),
            rs.getString("created_at")
    );

    private final JdbcTemplate jdbc;

    public MappingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<String> findPlaceholder(String originalValue, String ruleName) {
        return jdbc.query("""
                        SELECT placeholder
                        FROM pii_mappings
                        WHERE original_value = ? AND rule_name = ?
                        ORDER BY id ASC
                        LIMIT 1
                        """,
                        (rs, rowNum) -> rs.getString("placeholder"),
                        originalValue, ruleName)
                .stream()
                .findFirst();
    }

    public Optional<PiiMapping> findByPlaceholder(String placeholder) {
        return jdbc.query("""
                        SELECT id, placeholder, original_value, rule_name, created_at
                        FROM pii_mappings
                        WHERE placeholder = ?
                        """, ROW_MAPPER, placeholder)
                .stream()
                .findFirst();
    }

    public List<PiiMapping> findAll() {
        return jdbc.query("""
                SELECT id, placeholder, original_value, rule_name, created_at
                FROM pii_mappings
                ORDER BY id ASC
                """, ROW_MAPPER);
    }

    /**
     * Returns all placeholders using the given prefix, for example {{CARD_1}}, {{CARD_2}}.
     * Used to restore the sequence counter after a restart or cache reload.
     */
    public List<String> findPlaceholdersByPrefix(String prefix) {
        return jdbc.query("SELECT placeholder FROM pii_mappings WHERE placeholder LIKE ?",
                (rs, rowNum) -> rs.getString("placeholder"),
                "{{" + prefix + "_%");
    }

    public void insert(String placeholder, String originalValue, String ruleName, String createdAt) {
        jdbc.update("""
                        INSERT INTO pii_mappings (placeholder, original_value, rule_name, created_at)
                        VALUES (?, ?, ?, ?)
                        """,
                placeholder, originalValue, ruleName, createdAt);
    }

    public long count() {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM pii_mappings", Long.class);
        return count == null ? 0 : count;
    }
}
