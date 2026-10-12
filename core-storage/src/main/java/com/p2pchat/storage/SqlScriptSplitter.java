package com.p2pchat.storage;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Splits a SQL script into individual statements, honouring the places a {@code ;} is <i>not</i> a
 * terminator: line comments ({@code --}), block comments, single-quoted string literals (with
 * {@code ''} escapes), double-quoted / backtick / bracketed identifiers, and the body of a
 * {@code CREATE [TEMP] TRIGGER ... BEGIN ... END}, including {@code CASE ... END} expressions nested
 * inside it.
 *
 * <p>F-13c (pre-m6h-hardening-plan.md): {@code MigrationRunner} used to call {@code
 * script.split(";")}, which cut any of those constructs in half. It only worked because no shipped
 * script happened to contain one. This is still deliberately not a full SQL parser -- it knows just
 * enough lexical structure to find statement boundaries in SQLite DDL/DML scripts.
 *
 * <p>Comments are left inside the statement they precede (SQLite accepts them), but text that is
 * only comments and whitespace is dropped rather than returned as an empty "statement". An
 * unterminated string, quoted identifier or block comment throws instead of silently swallowing
 * the rest of the script into one statement.
 */
final class SqlScriptSplitter {

    private SqlScriptSplitter() {
    }

    static List<String> split(String script) {
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean hasCode = false;

        // Trigger tracking: only meaningful once the statement is known to be CREATE [TEMP] TRIGGER.
        int wordIndex = 0;
        boolean startsWithCreate = false;
        boolean sawTemp = false;
        boolean isTrigger = false;
        boolean inBody = false;
        int depth = 0; // BEGIN/CASE nesting inside a trigger; a ';' only terminates at depth 0

        int n = script.length();
        int i = 0;
        while (i < n) {
            char c = script.charAt(i);

            if (c == '-' && i + 1 < n && script.charAt(i + 1) == '-') {
                int end = script.indexOf('\n', i);
                end = end < 0 ? n : end; // leave the newline for the whitespace branch
                current.append(script, i, end);
                i = end;
            } else if (c == '/' && i + 1 < n && script.charAt(i + 1) == '*') {
                int end = script.indexOf("*/", i + 2);
                if (end < 0) {
                    throw new IllegalArgumentException("unterminated block comment starting at offset " + i);
                }
                current.append(script, i, end + 2);
                i = end + 2;
            } else if (c == '\'' || c == '"' || c == '`') {
                int end = endOfQuoted(script, i, c);
                current.append(script, i, end);
                hasCode = true;
                i = end;
            } else if (c == '[') {
                int end = script.indexOf(']', i + 1);
                if (end < 0) {
                    throw new IllegalArgumentException("unterminated [identifier] starting at offset " + i);
                }
                current.append(script, i, end + 1);
                hasCode = true;
                i = end + 1;
            } else if (c == ';' && depth == 0) {
                String statement = current.toString().trim();
                if (hasCode && !statement.isEmpty()) {
                    statements.add(statement);
                }
                current.setLength(0);
                hasCode = false;
                wordIndex = 0;
                startsWithCreate = false;
                sawTemp = false;
                isTrigger = false;
                inBody = false;
                i++;
            } else if (Character.isLetter(c) || c == '_') {
                int end = i + 1;
                while (end < n && (Character.isLetterOrDigit(script.charAt(end)) || script.charAt(end) == '_'
                        || script.charAt(end) == '$')) {
                    end++;
                }
                String word = script.substring(i, end).toUpperCase(Locale.ROOT);
                current.append(script, i, end);
                hasCode = true;

                if (wordIndex == 0) {
                    startsWithCreate = word.equals("CREATE");
                } else if (wordIndex == 1) {
                    if (word.equals("TEMP") || word.equals("TEMPORARY")) {
                        sawTemp = true;
                    } else if (word.equals("TRIGGER")) {
                        isTrigger = startsWithCreate;
                    }
                } else if (wordIndex == 2 && sawTemp && word.equals("TRIGGER")) {
                    isTrigger = startsWithCreate;
                }
                wordIndex++;

                if (isTrigger) {
                    if (word.equals("CASE")) {
                        depth++;
                    } else if (word.equals("BEGIN") && !inBody && depth == 0) {
                        inBody = true;
                        depth = 1;
                    } else if (word.equals("END") && depth > 0) {
                        depth--;
                    }
                }
                i = end;
            } else {
                current.append(c);
                if (!Character.isWhitespace(c)) {
                    hasCode = true;
                }
                i++;
            }
        }

        String last = current.toString().trim();
        if (hasCode && !last.isEmpty()) {
            statements.add(last);
        }
        return statements;
    }

    /** Index just past the closing quote of the quoted run starting at {@code start}; a doubled quote is an escape. */
    private static int endOfQuoted(String script, int start, char quote) {
        int n = script.length();
        int i = start + 1;
        while (i < n) {
            if (script.charAt(i) == quote) {
                if (i + 1 < n && script.charAt(i + 1) == quote) {
                    i += 2; // escaped quote
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        throw new IllegalArgumentException("unterminated " + quote + "-quoted text starting at offset " + start);
    }
}
