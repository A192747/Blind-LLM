package com.app.blindllm.service;

import java.util.regex.Pattern;

/**
 * One denied path glob loaded from the external UTF-8 file.
 *
 * @param number    one-based active line number, used only for startup errors
 * @param pattern   normalized glob as written in the file
 * @param directory whether the glob describes a directory (ends with
 *                  {@code /**})
 * @param regex     compiled matcher; compiled once at startup
 */
public record DeniedPathRule(int number, String pattern, boolean directory, Pattern regex) {

    public boolean matches(String candidate) {
        return regex.matcher(candidate).matches();
    }

    /**
     * Compiles a path glob into an anchored regular expression.
     *
     * <ul>
     *   <li>{@code **}{@code /} matches zero or more whole segments.</li>
     *   <li>a trailing {@code /**} matches the directory itself and everything
     *       below it.</li>
     *   <li>{@code *} and {@code ?} never cross a {@code /} boundary.</li>
     * </ul>
     */
    static Pattern compileGlob(String glob, boolean caseSensitive) {
        StringBuilder regex = new StringBuilder("^");
        int index = 0;
        while (index < glob.length()) {
            char current = glob.charAt(index);
            if (current == '/') {
                if (index + 3 == glob.length()
                        && glob.charAt(index + 1) == '*'
                        && glob.charAt(index + 2) == '*') {
                    regex.append("(?:/.*)?");
                    index += 3;
                    continue;
                }
                regex.append('/');
                index++;
            } else if (current == '*') {
                int end = index;
                while (end < glob.length() && glob.charAt(end) == '*') {
                    end++;
                }
                if (end < glob.length() && glob.charAt(end) == '/') {
                    regex.append("(?:.*/)?");
                    index = end + 1;
                } else {
                    regex.append(".*");
                    index = end;
                }
            } else if (current == '?') {
                regex.append("[^/]");
                index++;
            } else {
                appendLiteral(regex, current);
                index++;
            }
        }
        regex.append('$');

        int flags = Pattern.UNICODE_CASE;
        if (!caseSensitive) {
            flags |= Pattern.CASE_INSENSITIVE;
        }
        return Pattern.compile(regex.toString(), flags);
    }

    private static void appendLiteral(StringBuilder regex, char value) {
        if ("\\.^$|?*+()[]{}".indexOf(value) >= 0) {
            regex.append('\\');
        }
        regex.append(value);
    }

    /**
     * Normalizes a pattern from the file: Windows separators become slashes,
     * repeated slashes collapse, a leading {@code ./} is dropped, and a bare
     * trailing slash is treated as {@code /**}.
     */
    static String normalizePattern(String raw) {
        String pattern = raw.strip()
                .replace('\\', '/')
                .replaceAll("/{2,}", "/");
        while (pattern.startsWith("./")) {
            pattern = pattern.substring(2);
        }
        if (pattern.endsWith("/")) {
            pattern = pattern + "**";
        }
        return pattern;
    }
}
