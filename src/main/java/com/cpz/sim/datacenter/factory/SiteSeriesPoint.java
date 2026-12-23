package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * One confirmed tick of one run, as the series keeps it: the site, and every one of its rooms.
 *
 * <p>A point is built from a <b>single</b> publication of the coordinator and from nothing else, so
 * the site figures and the room figures it carries describe the same instant by construction and
 * cannot drift apart. It is a value: immutable, free of captures, sessions and models, and safe to
 * hand to a background writer.
 *
 * <h2>Time</h2>
 * <p>A point stores its tick index and derives everything else from the step of its run, which is
 * fixed for the whole run. The elapsed time is therefore {@code timeStep * tickIndex} computed on
 * {@link Duration}, which is exact arithmetic and never a double, and never a wall clock. The
 * rooms' own {@code elapsedSeconds} are checked against it when the point is built, so a room that
 * disagreed about the instant cannot enter the series.
 *
 * <h2>Order and cardinality</h2>
 * <p>{@link #rooms()} holds exactly one row per room the run declares, in the declared order. Not
 * one fewer, not one more, not in another order: the position of a row is as much part of the
 * answer as its contents, and a consumer may index it with
 * {@link SiteSeriesIdentity#findOrdinal(RoomCode)}.
 *
 * <h2>The aisle detail lives here too</h2>
 * <p>{@link #aisles()} holds the reduced aisle rows of the whole site in one flat list, ordered by
 * room and then by declared aisle, and {@link #aisles(RoomCode)} narrows it to one room. They are
 * part of <b>this</b> point rather than a series of their own, because a parallel aisle history
 * could fall behind this one by a tick, or survive a failure this one did not, and then the two
 * would disagree about what happened. Unlike the room rows, the aisle rows are not one per
 * declared aisle: an aisle the capture published no group for has no row, which says its detail
 * was unavailable and not that it was empty.
 *
 * <h2>What it is not</h2>
 * <p>A point is not retention. It does not know how long it will be kept, whether it will be
 * written anywhere or which other points exist. That belongs to the store, which this type knows
 * nothing about.
 *
 * @param identity  the names of the run the point belongs to, shared by every point of that run
 * @param tickIndex the confirmed tick, {@code >= 1}
 * @param site      what the whole site measured
 * @param rooms     what each room measured, in declared order
 * @param aisles    what each aisle measured, by room and then by declared aisle
 */
record SiteSeriesPoint(
        SiteSeriesIdentity identity,
        long tickIndex,
        SiteOperationalRow site,
        List<RoomOperationalRow> rooms,
        List<AisleOperationalRow> aisles
) {

    SiteSeriesPoint {
        Objects.requireNonNull(identity, "identity cannot be null");
        Objects.requireNonNull(site, "site cannot be null");
        Objects.requireNonNull(rooms, "rooms cannot be null");
        Objects.requireNonNull(aisles, "aisles cannot be null");
        if (tickIndex < 1L)
            throw new IllegalArgumentException("a point describes a confirmed tick: expected an index of"
                    + " at least 1, found " + tickIndex);
        rooms = List.copyOf(rooms);
        aisles = List.copyOf(aisles);
        List<RoomCode> declared = identity.roomCodes();
        if (rooms.size() != declared.size())
            throw new IllegalArgumentException("a point carries one row per declared room: the run"
                    + " declares " + declared.size() + " rooms and the point carries " + rooms.size());
        if (site.tickIndex() != tickIndex)
            throw new IllegalArgumentException("the site row stands on another tick: the point is at "
                    + tickIndex + " and the row at " + site.tickIndex());
        double elapsedSeconds = elapsedSecondsOf(identity.timeStep(), tickIndex);
        if (Double.compare(site.elapsedSeconds(), elapsedSeconds) != 0)
            throw new IllegalArgumentException("the site row reports another elapsed time: expected "
                    + elapsedSeconds + " s for tick " + tickIndex + ", found " + site.elapsedSeconds()
                    + " s");
        for (int index = 0; index < rooms.size(); index++) {
            RoomOperationalRow row = Objects.requireNonNull(rooms.get(index),
                    "rooms[" + index + "] cannot be null");
            RoomCode expected = declared.get(index);
            if (!expected.equals(row.roomCode()))
                throw new IllegalArgumentException("rooms[" + index + "] is room '"
                        + row.roomCode().value() + "' where the run declares '" + expected.value()
                        + "'; a point keeps the declared order");
            if (row.tickIndex() != tickIndex)
                throw new IllegalArgumentException("room '" + expected.value() + "' stands on another"
                        + " tick: the point is at " + tickIndex + " and the row at " + row.tickIndex());
            if (Double.compare(row.elapsedSeconds(), elapsedSeconds) != 0)
                throw new IllegalArgumentException("room '" + expected.value() + "' reports another"
                        + " elapsed time: expected " + elapsedSeconds + " s for tick " + tickIndex
                        + ", found " + row.elapsedSeconds() + " s");
        }
        requireAislesInDeclaredOrder(identity, aisles);
    }

    private static void requireAislesInDeclaredOrder(SiteSeriesIdentity identity,
            List<AisleOperationalRow> aisles) {
        int room = -1;
        int aisle = -1;
        List<RoomCode> declared = identity.roomCodes();
        for (int index = 0; index < aisles.size(); index++) {
            AisleOperationalRow row = Objects.requireNonNull(aisles.get(index),
                    "aisles[" + index + "] cannot be null");
            int nextRoom = identity.findOrdinal(row.roomCode()).orElseThrow(
                    () -> new IllegalArgumentException("the run does not declare room '"
                            + row.roomCode().value() + "', which an aisle row claims"));
            List<String> codes = identity.aisleCodes(row.roomCode());
            int nextAisle = codes.indexOf(row.aisleCode());
            if (nextAisle < 0)
                throw new IllegalArgumentException("room '" + row.roomCode().value() + "' does not"
                        + " declare the aisle '" + row.aisleCode() + "'; its aisles are " + codes);
            if (nextRoom < room || (nextRoom == room && nextAisle <= aisle))
                throw new IllegalArgumentException("aisles[" + index + "], room '"
                        + row.roomCode().value() + "' aisle '" + row.aisleCode() + "', breaks the"
                        + " declared order or repeats a pair already carried");
            room = nextRoom;
            aisle = nextAisle;
        }
    }

    private static double elapsedSecondsOf(Duration timeStep, long tickIndex) {
        return secondsOf(elapsedTimeOf(timeStep, tickIndex));
    }

    private static Duration elapsedTimeOf(Duration timeStep, long tickIndex) {
        try {
            return timeStep.multipliedBy(tickIndex);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("the elapsed time of tick " + tickIndex + " at a step of "
                    + timeStep + " overflows a Duration", overflow);
        }
    }

    private static double secondsOf(Duration elapsed) {
        return elapsed.toSeconds() + elapsed.toNanosPart() / 1_000_000_000.0;
    }

    /**
     * @return the id of the run this point belongs to; points of two runs never share it
     */
    String runId() {
        return identity.runId();
    }

    /**
     * The exact simulated time of the point, rebuilt from the step of its run.
     *
     * @return {@code timeStep * tickIndex}, exact
     */
    Duration elapsedTime() {
        return elapsedTimeOf(identity.timeStep(), tickIndex);
    }

    /**
     * @return the tick this point describes, with its index, its exact elapsed time and the step
     */
    SimulationTick tick() {
        return new SimulationTick(tickIndex, elapsedTime(), identity.timeStep());
    }

    /**
     * The row of one room.
     *
     * @param code the room to read
     * @return its row, empty when the run does not declare that room
     */
    Optional<RoomOperationalRow> findRoom(RoomCode code) {
        return identity.findOrdinal(code).map(rooms::get);
    }

    /**
     * The aisle rows of one room.
     *
     * @param code the room to read
     * @return its aisle rows in declared order; empty both for a room the run does not declare and
     *         for a room whose aisles published nothing on this tick. {@link
     *         SiteSeriesIdentity#findAisleCodes(RoomCode)} tells the two apart.
     */
    List<AisleOperationalRow> aisles(RoomCode code) {
        Objects.requireNonNull(code, "code cannot be null");
        int first = -1;
        int last = -1;
        for (int index = 0; index < aisles.size(); index++) {
            if (!code.equals(aisles.get(index).roomCode())) continue;
            if (first < 0) first = index;
            last = index;
        }
        return first < 0 ? List.of() : aisles.subList(first, last + 1);
    }
}
