package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One unit read back from disk: one run, one room, one period, with its rows.
 *
 * <p>A unit is self-contained on purpose. It repeats what does not change during a run - the run
 * id, the site, the step, the period length, the room and the seed that room was built from - so
 * that a file taken out of its directory still says what it is and how it was produced. Nothing in
 * it names a scenario file: a scenario does not have to come from one.
 *
 * @param path           where it was read from
 * @param runId          the run it belongs to
 * @param siteName       the site that run advanced
 * @param room           the room it describes
 * @param roomSeed       the seed that room was built from
 * @param timeStep       the step every room of the run advanced with
 * @param periodLength   how much simulated time a unit of this run covers
 * @param declaredRooms  the rooms of the site, in declared order
 * @param declaredAisles the aisles of this room, in declared order
 * @param periodIndex    which period this unit covers
 * @param periodStart    where that period starts, exclusive
 * @param periodEnd      where it ends, inclusive
 * @param firstTickIndex the first tick the unit really holds
 * @param lastTickIndex  the last one
 * @param tickCount      how many ticks it holds
 * @param complete       whether the period ran to its end rather than being closed early
 * @param rows           the rows, by section, in the order they were written
 */
record SiteArchiveUnit(
        Path path,
        String runId,
        String siteName,
        RoomCode room,
        long roomSeed,
        Duration timeStep,
        Duration periodLength,
        List<String> declaredRooms,
        List<String> declaredAisles,
        long periodIndex,
        Duration periodStart,
        Duration periodEnd,
        long firstTickIndex,
        long lastTickIndex,
        int tickCount,
        boolean complete,
        Map<SiteArchiveSchema.Section, List<SiteArchiveRow>> rows
) {

    SiteArchiveUnit {
        Objects.requireNonNull(path, "path cannot be null");
        Objects.requireNonNull(runId, "runId cannot be null");
        Objects.requireNonNull(siteName, "siteName cannot be null");
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(timeStep, "timeStep cannot be null");
        Objects.requireNonNull(periodLength, "periodLength cannot be null");
        Objects.requireNonNull(periodStart, "periodStart cannot be null");
        Objects.requireNonNull(periodEnd, "periodEnd cannot be null");
        declaredRooms = List.copyOf(Objects.requireNonNull(declaredRooms,
                "declaredRooms cannot be null"));
        declaredAisles = List.copyOf(Objects.requireNonNull(declaredAisles,
                "declaredAisles cannot be null"));
        rows = Map.copyOf(Objects.requireNonNull(rows, "rows cannot be null"));
    }

    /**
     * The rows of one section.
     *
     * @param section the section to read
     * @return its rows, in the order they were written, possibly empty
     */
    List<SiteArchiveRow> rowsOf(SiteArchiveSchema.Section section) {
        Objects.requireNonNull(section, "section cannot be null");
        return rows.getOrDefault(section, List.of());
    }

    /**
     * @return how many rows the unit carries in all its tick sections
     */
    int totalRows() {
        int total = 0;
        for (List<SiteArchiveRow> section : rows.values()) total += section.size();
        return total;
    }
}
