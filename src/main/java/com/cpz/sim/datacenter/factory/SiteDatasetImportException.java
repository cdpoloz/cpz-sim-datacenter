package com.cpz.sim.datacenter.factory;

import java.util.List;
import java.util.Objects;

/**
 * The whole reason a run's datasets were refused, with every diagnostic it collected.
 *
 * <p>Thrown once, after every replayed room has been examined, so a run that has three problems in
 * two rooms is told about all three. The site is left untouched: nothing was assembled, advanced or
 * published, and there is no half-imported run to clean up.
 *
 * @author CPZ
 */
final class SiteDatasetImportException extends IllegalArgumentException {

    private final transient List<SiteDatasetImportIssue> diagnostics;

    /**
     * @param diagnostics every diagnostic the import collected, in the order it collected them
     *
     * @throws NullPointerException if {@code diagnostics} is {@code null}
     * @throws IllegalArgumentException if {@code diagnostics} is empty
     */
    SiteDatasetImportException(List<SiteDatasetImportIssue> diagnostics) {
        super(describe(diagnostics));
        this.diagnostics = List.copyOf(diagnostics);
    }

    /**
     * Every diagnostic this import collected.
     *
     * @return the diagnostics, unmodifiable and in collection order
     */
    List<SiteDatasetImportIssue> diagnostics() {
        return diagnostics;
    }

    /** The first ten, which is as much as a message can usefully carry. */
    private static String describe(List<SiteDatasetImportIssue> diagnostics) {
        Objects.requireNonNull(diagnostics, "diagnostics cannot be null");
        if (diagnostics.isEmpty())
            throw new IllegalArgumentException("diagnostics cannot be empty");
        StringBuilder text = new StringBuilder("the datasets of this run were refused: ")
                .append(diagnostics.size()).append(" diagnostics");
        int shown = Math.min(10, diagnostics.size());
        for (int index = 0; index < shown; index++)
            text.append("\n  ").append(diagnostics.get(index).describe());
        if (shown < diagnostics.size())
            text.append("\n  ... and ").append(diagnostics.size() - shown).append(" more");
        return text.toString();
    }
}
