package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.dataset.DatasetIssue;
import com.cpz.sim.datacenter.model.RoomCode;

import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * One reason a room's workbook was not accepted, located as precisely as the source allows.
 *
 * <p>Immutable, and carried by value. The room and the workbook are always known, because a site
 * imports room by room; the sheet, the row and the field are known only when the rule that failed
 * had a row to point at, so they are optional rather than filled in with a zero or an empty string
 * that would read like a real location. Nothing is invented: a rule that could not say where the
 * problem is says so by leaving those absent.
 *
 * <p>A cause is kept the way {@link SiteStepFailure} keeps one: its type and its message, read
 * once and defensively, never the throwable itself. A diagnostic outlives the attempt that produced
 * it and is compared by value, and a throwable is neither immutable nor comparable.
 *
 * @param phase which part of the import this belongs to
 * @param room the room whose workbook this is
 * @param workbook the file the run named for that room
 * @param severity {@code ERROR} or {@code WARNING}, as the dataset rules classify it; both stop a
 *        run, because an unresolved warning is not an approved observation
 * @param sheet the worksheet, when the rule had one
 * @param excelRow the one-based row as the spreadsheet numbers it, when the rule had one
 * @param field the field, when the rule had one
 * @param message what is wrong, in the words of the rule that found it
 * @param causeType the type of the original exception, when one was caught
 * @param causeMessage its message, when it had one and could produce it
 *
 * @author CPZ
 */
record SiteDatasetImportIssue(
        SiteDatasetImportPhase phase,
        RoomCode room,
        Path workbook,
        DatasetIssue.Severity severity,
        Optional<String> sheet,
        OptionalInt excelRow,
        Optional<String> field,
        String message,
        Optional<Class<? extends Throwable>> causeType,
        Optional<String> causeMessage
) {

    /**
     * @throws NullPointerException if any component is {@code null}
     */
    SiteDatasetImportIssue {
        Objects.requireNonNull(phase, "phase cannot be null");
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(workbook, "workbook cannot be null");
        Objects.requireNonNull(severity, "severity cannot be null");
        Objects.requireNonNull(sheet, "sheet cannot be null");
        Objects.requireNonNull(excelRow, "excelRow cannot be null");
        Objects.requireNonNull(field, "field cannot be null");
        Objects.requireNonNull(message, "message cannot be null");
        Objects.requireNonNull(causeType, "causeType cannot be null");
        Objects.requireNonNull(causeMessage, "causeMessage cannot be null");
    }

    /**
     * A diagnostic of a rule that has no row to point at.
     *
     * @param phase which part of the import this belongs to
     * @param room the room whose workbook this is
     * @param workbook the file the run named for that room
     * @param message what is wrong
     * @return the diagnostic
     */
    static SiteDatasetImportIssue of(SiteDatasetImportPhase phase, RoomCode room, Path workbook,
            String message) {
        return new SiteDatasetImportIssue(phase, room, workbook, DatasetIssue.Severity.ERROR,
                Optional.empty(), OptionalInt.empty(), Optional.empty(), message,
                Optional.empty(), Optional.empty());
    }

    /**
     * A diagnostic of a rule that failed with an exception.
     *
     * <p>The cause is read exactly once and through a guard, because an exception that cannot
     * produce its own message must not replace the diagnostic with a second failure.
     *
     * @param phase which part of the import this belongs to
     * @param room the room whose workbook this is
     * @param workbook the file the run named for that room
     * @param message what was being attempted
     * @param cause the exception that stopped it
     * @return the diagnostic
     */
    static SiteDatasetImportIssue caused(SiteDatasetImportPhase phase, RoomCode room, Path workbook,
            String message, Throwable cause) {
        Objects.requireNonNull(cause, "cause cannot be null");
        return new SiteDatasetImportIssue(phase, room, workbook, DatasetIssue.Severity.ERROR,
                Optional.empty(), OptionalInt.empty(), Optional.empty(), message,
                Optional.of(cause.getClass()), messageOf(cause));
    }

    /**
     * The site-level form of a diagnostic the dataset validator produced.
     *
     * <p>The source coordinates are kept exactly as the validator reported them, and only the ones
     * it actually filled in are kept: a blank sheet, a row of zero or a blank field mean the rule
     * had nothing to point at, and they stay absent here instead of becoming a location.
     *
     * @param room the room whose workbook this is
     * @param workbook the file the run named for that room
     * @param issue the diagnostic as the dataset validator reported it
     * @return the diagnostic
     */
    static SiteDatasetImportIssue from(RoomCode room, Path workbook, DatasetIssue issue) {
        Objects.requireNonNull(issue, "issue cannot be null");
        return new SiteDatasetImportIssue(SiteDatasetImportPhase.VALIDATION, room, workbook,
                issue.severity(),
                issue.sheet() == null || issue.sheet().isBlank()
                        ? Optional.empty() : Optional.of(issue.sheet()),
                issue.excelRow() > 0 ? OptionalInt.of(issue.excelRow()) : OptionalInt.empty(),
                issue.field() == null || issue.field().isBlank()
                        ? Optional.empty() : Optional.of(issue.field()),
                issue.message() == null ? "" : issue.message(),
                Optional.empty(), Optional.empty());
    }

    /**
     * One line a person can read, with everything this diagnostic actually knows.
     *
     * @return the description
     */
    String describe() {
        StringBuilder text = new StringBuilder()
                .append(severity).append(' ').append(phase)
                .append(" room '").append(room.value()).append('\'')
                .append(" workbook '").append(workbook).append('\'');
        sheet.ifPresent(name -> text.append(" sheet '").append(name).append('\''));
        excelRow.ifPresent(row -> text.append(" row ").append(row));
        field.ifPresent(name -> text.append(" field '").append(name).append('\''));
        text.append(": ").append(message);
        causeType.ifPresent(type -> text.append(" [").append(type.getName())
                .append(causeMessage.map(detail -> ": " + detail).orElse("")).append(']'));
        return text.toString();
    }

    /** Reads a cause's message once, and treats a cause that cannot produce one as having none. */
    private static Optional<String> messageOf(Throwable cause) {
        try {
            return Optional.ofNullable(cause.getMessage());
        } catch (RuntimeException unreadable) {
            return Optional.empty();
        }
    }
}
