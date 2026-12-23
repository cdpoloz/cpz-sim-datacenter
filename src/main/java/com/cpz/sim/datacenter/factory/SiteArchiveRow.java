package com.cpz.sim.datacenter.factory;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * One row read back from a unit, reached by column name rather than by position.
 *
 * <p>The fields are the text exactly as the file holds it. The accessors apply the rules of
 * {@link SiteArchiveSchema}: a {@code DOUBLE} comes back bit for bit, a list comes back as its
 * elements, and an empty field is absence on a nullable column and the empty string on a required
 * one. Asking for a column the section does not have is a mistake, not an absence, and says so.
 *
 * @param section which section the row belongs to
 * @param fields  its fields, one per column of that section
 */
record SiteArchiveRow(SiteArchiveSchema.Section section, List<String> fields) {

    SiteArchiveRow {
        Objects.requireNonNull(section, "section cannot be null");
        fields = List.copyOf(Objects.requireNonNull(fields, "fields cannot be null"));
        if (fields.size() != section.width())
            throw new IllegalArgumentException("section " + section.sectionName() + " takes "
                    + section.width() + " columns and this row carries " + fields.size());
    }

    /**
     * @param column the column to read
     * @return its field, exactly as the file holds it
     */
    String field(String column) {
        int index = section.indexOf(column).orElseThrow(() -> new IllegalArgumentException(
                "section " + section.sectionName() + " has no column '" + column + "'"));
        return fields.get(index);
    }

    /**
     * @param column a required {@code STRING} column
     * @return its text, which may legitimately be empty
     */
    String text(String column) {
        return field(column);
    }

    /**
     * @param column a nullable column
     * @return its text, empty when the field is absent
     */
    Optional<String> optionalText(String column) {
        String field = field(column);
        return field.isEmpty() ? Optional.empty() : Optional.of(field);
    }

    /**
     * @param column a {@code DOUBLE} column
     * @return the same {@code double} that was written, {@code NaN} included
     */
    double number(String column) {
        return SiteArchiveText.parseNumber(field(column));
    }

    /**
     * @param column an {@code INT} or {@code LONG} column
     * @return the whole number it holds
     */
    long whole(String column) {
        return SiteArchiveText.parseWhole(field(column));
    }

    /**
     * @param column a {@code BOOLEAN} column
     * @return the flag it holds
     */
    boolean flag(String column) {
        return SiteArchiveText.parseFlag(field(column));
    }

    /**
     * @param column a {@code LIST} column
     * @return its elements, in order; an empty field is the empty list
     */
    List<String> list(String column) {
        return SiteArchiveText.parseList(field(column));
    }
}
