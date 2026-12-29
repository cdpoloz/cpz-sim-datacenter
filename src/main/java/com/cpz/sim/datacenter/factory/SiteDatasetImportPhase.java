package com.cpz.sim.datacenter.factory;

/**
 * Which part of importing one room's workbook a diagnostic belongs to.
 *
 * <p>Four different questions, kept apart because the answer to one says nothing about the others.
 * A file that cannot be opened is not a dataset that disagrees with its link, and a dataset that
 * passes every rule can still be missing the one metric the run's mode needs. Reporting them under
 * one heading would hide which of the four has to be fixed.
 *
 * @author CPZ
 */
enum SiteDatasetImportPhase {

    /** Reading the bytes of the workbook and parsing them into observations. */
    READ,

    /** Comparing what the run declared the workbook would carry with what it carries. */
    LINK,

    /** The dataset's own rules, against its metadata and against the installed room. */
    VALIDATION,

    /** Whether every server sample carries the metric the effective mode replays. */
    METRIC
}
