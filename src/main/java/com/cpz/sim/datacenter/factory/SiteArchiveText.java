package com.cpz.sim.datacenter.factory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Turning values into fields and fields back into values, and nothing else.
 *
 * <p>One place decides every question the text raises - what gets quoted, how a list is joined,
 * how a {@code double} is spelled, what an empty field means - so the writer and the reader cannot
 * answer them differently. The rules themselves are documented on {@link SiteArchiveSchema}.
 *
 * <p>No wall clock, no locale and no formatter: {@link Double#toString(double)} and
 * {@link Double#parseDouble(String)} are locale-independent and round-trip every finite value,
 * both zeros, both infinities and {@code NaN}.
 */
final class SiteArchiveText {

    private static final char SEPARATOR = ',';
    private static final char QUOTE = '"';

    private SiteArchiveText() {
        throw new AssertionError("SiteArchiveText is a codec and is not instantiable");
    }

    /**
     * Writes one line of fields.
     *
     * @param fields the fields, already turned into text
     * @return the line, without its line break
     */
    static String line(List<String> fields) {
        StringBuilder text = new StringBuilder();
        for (int index = 0; index < fields.size(); index++) {
            if (index > 0) text.append(SEPARATOR);
            text.append(quoteIfNeeded(fields.get(index)));
        }
        return text.toString();
    }

    /**
     * Reads one line back into fields.
     *
     * @param line the line, without its line break
     * @return the fields, each exactly what it was before it was written
     * @throws IllegalArgumentException if a quoted field is never closed
     */
    static List<String> fields(String line) {
        Objects.requireNonNull(line, "line cannot be null");
        List<String> fields = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        int index = 0;
        while (index < line.length()) {
            char character = line.charAt(index);
            if (quoted) {
                if (character == QUOTE) {
                    if (index + 1 < line.length() && line.charAt(index + 1) == QUOTE) {
                        field.append(QUOTE);
                        index += 2;
                        continue;
                    }
                    quoted = false;
                    index++;
                    continue;
                }
                field.append(character);
                index++;
                continue;
            }
            if (character == QUOTE && field.isEmpty()) {
                quoted = true;
                index++;
                continue;
            }
            if (character == SEPARATOR) {
                fields.add(field.toString());
                field.setLength(0);
                index++;
                continue;
            }
            field.append(character);
            index++;
        }
        if (quoted)
            throw new IllegalArgumentException("a quoted field was never closed: " + line);
        fields.add(field.toString());
        return List.copyOf(fields);
    }

    private static String quoteIfNeeded(String field) {
        boolean needed = false;
        for (int index = 0; index < field.length(); index++) {
            char character = field.charAt(index);
            if (character == SEPARATOR || character == QUOTE || character == '\n'
                    || character == '\r') {
                needed = true;
                break;
            }
        }
        // A field that starts with a quote would be read as a quoted field even if nothing else
        // required quoting, so it is quoted too.
        if (!needed && !field.isEmpty() && field.charAt(0) == QUOTE) needed = true;
        if (!needed) return field;
        StringBuilder text = new StringBuilder(field.length() + 2).append(QUOTE);
        for (int index = 0; index < field.length(); index++) {
            char character = field.charAt(index);
            if (character == QUOTE) text.append(QUOTE);
            text.append(character);
        }
        return text.append(QUOTE).toString();
    }

    /**
     * @param value a number
     * @return the shortest text that reads back to the same bits
     */
    static String number(double value) {
        return Double.toString(value);
    }

    /**
     * @param field the text of a {@code DOUBLE} column
     * @return the number it spells
     * @throws IllegalArgumentException if it spells none
     */
    static double parseNumber(String field) {
        try {
            return Double.parseDouble(field);
        } catch (NumberFormatException malformed) {
            throw new IllegalArgumentException("not a number: '" + field + "'", malformed);
        }
    }

    /**
     * @param value a flag
     * @return {@code true} or {@code false}
     */
    static String flag(boolean value) {
        return Boolean.toString(value);
    }

    /**
     * @param field the text of a {@code BOOLEAN} column
     * @return the flag it spells
     * @throws IllegalArgumentException if it spells neither
     */
    static boolean parseFlag(String field) {
        if ("true".equals(field)) return true;
        if ("false".equals(field)) return false;
        throw new IllegalArgumentException("not a flag: '" + field + "'");
    }

    /**
     * @param field the text of a whole-number column
     * @return the number it spells
     * @throws IllegalArgumentException if it spells none
     */
    static long parseWhole(String field) {
        try {
            return Long.parseLong(field);
        } catch (NumberFormatException malformed) {
            throw new IllegalArgumentException("not a whole number: '" + field + "'", malformed);
        }
    }

    /**
     * Joins the elements of a list into one field.
     *
     * @param elements the elements, in order
     * @return the field
     * @throws IllegalArgumentException if an element holds the list separator, which would split it
     */
    static String list(List<String> elements) {
        StringBuilder text = new StringBuilder();
        for (int index = 0; index < elements.size(); index++) {
            String element = elements.get(index);
            if (element.indexOf(SiteArchiveSchema.LIST_SEPARATOR) >= 0)
                throw new IllegalArgumentException("an element of a list cannot hold '"
                        + SiteArchiveSchema.LIST_SEPARATOR + "', which separates them: " + element);
            if (index > 0) text.append(SiteArchiveSchema.LIST_SEPARATOR);
            text.append(element);
        }
        return text.toString();
    }

    /**
     * Splits one field back into the elements of a list.
     *
     * @param field the field
     * @return the elements; an empty field is the empty list, never a list of one empty element
     */
    static List<String> parseList(String field) {
        if (field.isEmpty()) return List.of();
        List<String> elements = new ArrayList<>();
        int start = 0;
        while (true) {
            int next = field.indexOf(SiteArchiveSchema.LIST_SEPARATOR, start);
            if (next < 0) {
                elements.add(field.substring(start));
                break;
            }
            elements.add(field.substring(start, next));
            start = next + 1;
        }
        return List.copyOf(elements);
    }
}
