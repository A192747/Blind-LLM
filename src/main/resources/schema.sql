CREATE TABLE IF NOT EXISTS regex_rules (
    id                 INTEGER PRIMARY KEY AUTOINCREMENT,
    name               TEXT    UNIQUE NOT NULL,
    placeholder_prefix TEXT    NOT NULL,
    pattern            TEXT    NOT NULL,
    ignore_case        BOOLEAN NOT NULL DEFAULT 0,
    priority           INTEGER NOT NULL DEFAULT 100,
    enabled            BOOLEAN NOT NULL DEFAULT 1,
    source             TEXT    NOT NULL DEFAULT 'API'
);

CREATE INDEX IF NOT EXISTS idx_regex_rules_priority ON regex_rules (priority);

CREATE TABLE IF NOT EXISTS pii_mappings (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    placeholder    TEXT UNIQUE NOT NULL,
    original_value TEXT NOT NULL,
    rule_name      TEXT NOT NULL,
    created_at     TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_pii_mappings_original_value ON pii_mappings (original_value);
CREATE INDEX IF NOT EXISTS idx_pii_mappings_placeholder ON pii_mappings (placeholder);
CREATE INDEX IF NOT EXISTS idx_pii_mappings_rule_name ON pii_mappings (rule_name);
