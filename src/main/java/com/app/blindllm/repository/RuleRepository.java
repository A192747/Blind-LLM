package com.app.blindllm.repository;

import com.app.blindllm.domain.RegexRule;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public class RuleRepository {

    private static final RowMapper<RegexRule> ROW_MAPPER = (rs, rowNum) -> new RegexRule(
            rs.getLong("id"),
            rs.getString("name"),
            rs.getString("placeholder_prefix"),
            rs.getString("pattern"),
            rs.getInt("ignore_case") != 0,
            rs.getInt("priority"),
            rs.getInt("enabled") != 0,
            rs.getString("source")
    );

    private final JdbcTemplate jdbc;

    public RuleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<RegexRule> findAll() {
        return jdbc.query("""
                SELECT id, name, placeholder_prefix, pattern, ignore_case, priority, enabled, source
                FROM regex_rules
                ORDER BY priority ASC, id ASC
                """, ROW_MAPPER);
    }

    public Optional<RegexRule> findById(long id) {
        return jdbc.query("""
                        SELECT id, name, placeholder_prefix, pattern, ignore_case, priority, enabled, source
                        FROM regex_rules
                        WHERE id = ?
                        """, ROW_MAPPER, id)
                .stream()
                .findFirst();
    }

    public Optional<RegexRule> findByName(String name) {
        return jdbc.query("""
                        SELECT id, name, placeholder_prefix, pattern, ignore_case, priority, enabled, source
                        FROM regex_rules
                        WHERE name = ?
                        """, ROW_MAPPER, name)
                .stream()
                .findFirst();
    }

    /**
     * Inserts a config rule, or updates the existing rule with the same name.
     * Rules created through the REST API are never overwritten by this method
     * unless the config explicitly declares the same name.
     */
    public void upsertConfigRule(String name,
                                 String placeholderPrefix,
                                 String pattern,
                                 boolean ignoreCase,
                                 int priority,
                                 boolean enabled) {
        jdbc.update("""
                        INSERT INTO regex_rules
                            (name, placeholder_prefix, pattern, ignore_case, priority, enabled, source)
                        VALUES (?, ?, ?, ?, ?, ?, 'CONFIG')
                        ON CONFLICT(name) DO UPDATE SET
                            placeholder_prefix = excluded.placeholder_prefix,
                            pattern = excluded.pattern,
                            ignore_case = excluded.ignore_case,
                            priority = excluded.priority,
                            enabled = excluded.enabled,
                            source = 'CONFIG'
                        """,
                name, placeholderPrefix, pattern, ignoreCase ? 1 : 0, priority, enabled ? 1 : 0);
    }

    public void insertApiRule(String name,
                              String placeholderPrefix,
                              String pattern,
                              boolean ignoreCase,
                              int priority,
                              boolean enabled) {
        jdbc.update("""
                        INSERT INTO regex_rules
                            (name, placeholder_prefix, pattern, ignore_case, priority, enabled, source)
                        VALUES (?, ?, ?, ?, ?, ?, 'API')
                        """,
                name, placeholderPrefix, pattern, ignoreCase ? 1 : 0, priority, enabled ? 1 : 0);
    }

    public boolean updateEnabled(long id, boolean enabled) {
        return jdbc.update("UPDATE regex_rules SET enabled = ? WHERE id = ?", enabled ? 1 : 0, id) > 0;
    }

    public boolean deleteById(long id) {
        return jdbc.update("DELETE FROM regex_rules WHERE id = ?", id) > 0;
    }
}
