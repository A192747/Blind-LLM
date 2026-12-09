package com.app.blindllm.service;

/**
 * One replacement instruction loaded from the rules file.
 *
 * @param number      one-based position of the active line in the file
 * @param source      literal text to replace in requests
 * @param replacement text written instead of {@code source}; by default
 *                    {@code {{REPLACED_<number>}}}
 */
public record ReplacementRule(int number, String source, String replacement) {
}
