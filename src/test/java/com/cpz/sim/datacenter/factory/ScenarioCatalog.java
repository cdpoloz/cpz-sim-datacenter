package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.RoomCode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The eight validation scenarios, written down as values rather than described in prose.
 *
 * <p>Each entry fixes everything a run needs to be reproducible — the global seed and the effective
 * seed of every room, the declared order, the modes and granularities, the topology, which servers
 * are installed offline, {@code S}, {@code Δ}, {@code N}, the retentions, where the inputs come
 * from, the interventions and what is expected — so that a scenario can be checked for consistency
 * on its own, before any of it is run, and so two stages cannot drift into running slightly
 * different things under the same name.
 *
 * <p>Nothing here builds a site, opens a file or touches a clock. The catalogue is a description;
 * the stages that use it build what it describes with {@link SiteDatasetFixtures} and
 * {@link SiteDatasetRunScenario}, which already generate observations with the published rule and
 * write real {@code 0.1-proposed} workbooks from the project's own blank template.
 *
 * <p><b>The ordinary suite stands alone.</b> Every permanent scenario generates its own resources,
 * in memory or in a temporary directory, and none of them reads a file the project does not
 * produce, reaches the network or names a path of the machine it runs on. {@code E07} is a contrast
 * against workbooks prepared outside the repository and is therefore <b>not</b> a permanent test;
 * {@code E08} is the parameterised large site the volume harness drives, and carries no
 * {@code @Test} of its own, so the ordinary suite never runs it.
 *
 * @author CPZ
 */
final class ScenarioCatalog {

    /** The common start of every grid in the catalogue, and of the external fixtures. */
    static final Instant START = SiteDatasetFixtures.START;

    /** The global seed the catalogue runs with, unless a case says otherwise. */
    static final long GLOBAL_SEED = SiteDatasetRunScenario.SEED;

    private ScenarioCatalog() {
        throw new AssertionError("ScenarioCatalog is a static helper and is not instantiable");
    }

    /** Where a room's server inputs come from. */
    enum Inputs {
        /** The seeded generators, as every run did before datasets existed. */
        SYNTHETIC,
        /** A normalised workbook, written by the fixtures and read by the production importer. */
        REPLAY
    }

    /** Whether a case belongs to the ordinary Maven suite. */
    enum Suite {
        /** Permanent, self-contained and run by {@code mvn test}. */
        ORDINARY,
        /** Driven by a stage's own harness, deliberately outside {@code mvn test}. */
        EXTERNAL
    }

    /**
     * One room of one scenario.
     *
     * @param code its room code, used exactly as written
     * @param inputs where its server inputs come from
     * @param mode the mode it <b>runs</b> with, which may differ from the one it declares
     * @param declaredMode the mode its configuration declares
     * @param power its power granularity, never substituted by a plan
     * @param temperature its temperature granularity, never substituted by a plan
     * @param installed how many servers it installs
     * @param offline how many of those are installed {@code OFFLINE}
     * @param sampleOffsetSeconds the seconds after {@code S} it was sampled at, empty when generated
     * @param hold how long one of its observations stays usable, absent when generated
     */
    record Room(
            String code,
            Inputs inputs,
            DatacenterDataInputMode mode,
            DatacenterDataInputMode declaredMode,
            PowerInputGranularity power,
            TemperatureInputGranularity temperature,
            int installed,
            int offline,
            List<Integer> sampleOffsetSeconds,
            Optional<Duration> hold
    ) {

        Room {
            Objects.requireNonNull(code, "code cannot be null");
            Objects.requireNonNull(inputs, "inputs cannot be null");
            Objects.requireNonNull(mode, "mode cannot be null");
            sampleOffsetSeconds = List.copyOf(sampleOffsetSeconds);
            Objects.requireNonNull(hold, "hold cannot be null");
            if (installed < 1) throw new IllegalArgumentException(code + " installs nothing");
            if (offline < 0 || offline > installed)
                throw new IllegalArgumentException(code + " cannot have " + offline + " offline of "
                        + installed + " installed");
            if (inputs == Inputs.REPLAY) {
                if (sampleOffsetSeconds.isEmpty())
                    throw new IllegalArgumentException(code + " replays and declares no samples");
                if (hold.isEmpty())
                    throw new IllegalArgumentException(code + " replays and declares no retention");
                if (mode == DatacenterDataInputMode.TEMPERATURE_DRIVEN)
                    throw new IllegalArgumentException(code + " cannot replay TEMPERATURE_DRIVEN");
                if (mode == DatacenterDataInputMode.POWER_DRIVEN
                        && power == PowerInputGranularity.RACK)
                    throw new IllegalArgumentException(code
                            + " cannot replay POWER_DRIVEN over RACK granularity");
            } else if (!sampleOffsetSeconds.isEmpty() || hold.isPresent())
                throw new IllegalArgumentException(code + " generates and must declare no samples");
        }

        RoomCode roomCode() {
            return new RoomCode(code);
        }

        /** How many servers of this room are online at the start. */
        int online() {
            return installed - offline;
        }

        /** The effective seed this room is built from, derived from the global seed by its code. */
        long effectiveSeed(long globalSeed) {
            return RoomSeedPolicy.derive(globalSeed, code);
        }

        /** Whether the plan substitutes a mode this room did not declare. */
        boolean substitutesMode() {
            return mode != declaredMode;
        }
    }

    /**
     * One scenario.
     *
     * @param id its identifier, {@code E01} to {@code E08}
     * @param purpose what it exists to demonstrate
     * @param suite whether the ordinary Maven suite runs it
     * @param globalSeed the seed every room's effective seed derives from
     * @param rooms its rooms, in declared order
     * @param startUtc {@code S}, absent when the scenario has no plan
     * @param points {@code N}, absent when the scenario has no plan
     * @param step {@code Δ}, the step the whole site advances with
     * @param interventions the targeted orders the scenario gives, in order
     * @param expectations what it asserts, in words a reader can check against the run
     */
    record Scenario(
            String id,
            String purpose,
            Suite suite,
            long globalSeed,
            List<Room> rooms,
            Optional<Instant> startUtc,
            Optional<Integer> points,
            Duration step,
            List<String> interventions,
            List<String> expectations
    ) {

        Scenario {
            Objects.requireNonNull(id, "id cannot be null");
            Objects.requireNonNull(purpose, "purpose cannot be null");
            Objects.requireNonNull(suite, "suite cannot be null");
            rooms = List.copyOf(rooms);
            Objects.requireNonNull(startUtc, "startUtc cannot be null");
            Objects.requireNonNull(points, "points cannot be null");
            Objects.requireNonNull(step, "step cannot be null");
            interventions = List.copyOf(interventions);
            expectations = List.copyOf(expectations);
            if (rooms.isEmpty()) throw new IllegalArgumentException(id + " declares no room");
            if (step.isZero() || step.isNegative())
                throw new IllegalArgumentException(id + " must advance with a positive step");
            // The accessors read the fields, which the canonical constructor has not assigned yet,
            // so validation here works from the parameters alone.
            boolean anyReplay = rooms.stream().anyMatch(room -> room.inputs() == Inputs.REPLAY);
            if (anyReplay && (startUtc.isEmpty() || points.isEmpty()))
                throw new IllegalArgumentException(id + " replays and declares no grid");
            if (points.isPresent() && (points.orElseThrow() < 1
                    || points.orElseThrow() > SiteDatasetPlan.MAX_POINTS))
                throw new IllegalArgumentException(id + " asks for " + points.orElseThrow()
                        + " points, outside 1.." + SiteDatasetPlan.MAX_POINTS);
            if (expectations.isEmpty())
                throw new IllegalArgumentException(id + " asserts nothing");
            List<String> codes = rooms.stream().map(Room::code).toList();
            if (codes.size() != codes.stream().distinct().count())
                throw new IllegalArgumentException(id + " names a room twice: " + codes);
        }

        /** Whether any room of this scenario is driven by a workbook. */
        boolean replays() {
            return rooms.stream().anyMatch(room -> room.inputs() == Inputs.REPLAY);
        }

        /** The rooms driven by a workbook, in declared order. */
        List<Room> replayed() {
            return rooms.stream().filter(room -> room.inputs() == Inputs.REPLAY).toList();
        }

        /** How many servers the whole site installs. */
        int installed() {
            return rooms.stream().mapToInt(Room::installed).sum();
        }

        /** The instant point {@code k} asks for, which is {@code S + (k-1)·Δ}. */
        Instant queryAt(int point) {
            if (startUtc.isEmpty()) throw new IllegalStateException(id + " has no grid");
            if (point < 1 || point > points.orElseThrow())
                throw new IllegalArgumentException("point must be 1.." + points.orElseThrow());
            return startUtc.orElseThrow().plus(step.multipliedBy(point - 1L));
        }

        /** Where the engine stands at point {@code k}, which is {@code k·Δ}. */
        Duration engineElapsedAt(int point) {
            if (point < 1) throw new IllegalArgumentException("point must be at least one");
            return step.multipliedBy(point);
        }
    }

    private static Room replay(String code, DatacenterDataInputMode mode,
            DatacenterDataInputMode declared, int installed, int offline, List<Integer> offsets,
            Duration hold) {
        return new Room(code, Inputs.REPLAY, mode, declared, PowerInputGranularity.SERVER,
                TemperatureInputGranularity.RACK, installed, offline, offsets, Optional.of(hold));
    }

    private static Room synthetic(String code, DatacenterDataInputMode mode,
            PowerInputGranularity power, TemperatureInputGranularity temperature, int installed,
            int offline) {
        return new Room(code, Inputs.SYNTHETIC, mode, mode, power, temperature, installed, offline,
                List.of(), Optional.empty());
    }

    /** The sampling offsets of the first external room: every three seconds, holding three. */
    static final List<Integer> OFFSETS_3S = List.of(0, 3, 6, 9);
    /** The sampling offsets of the second external room: every two seconds, holding two. */
    static final List<Integer> OFFSETS_2S = List.of(0, 2, 4, 6, 8, 10);
    /** The retention of the first external room. */
    static final Duration HOLD_3S = Duration.ofSeconds(3);
    /** The retention of the second external room. */
    static final Duration HOLD_2S = Duration.ofSeconds(2);

    /** E01: one room, loaded the traditional way, with no site around it. */
    static Scenario e01() {
        return new Scenario("E01", "one room through the traditional JSON route, as a reference",
                Suite.ORDINARY, GLOBAL_SEED,
                List.of(synthetic("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN,
                        PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, 8, 0)),
                Optional.empty(), Optional.empty(), Duration.ofSeconds(1), List.of(),
                List.of("the traditional composition advances and publishes without a site",
                        "its captured steps are the reference E02 is compared against"));
    }

    /** E02: the same room in site form, which must come out bit for bit the same. */
    static Scenario e02() {
        return new Scenario("E02", "the same room in site form, with an identical effective seed",
                Suite.ORDINARY, GLOBAL_SEED,
                List.of(synthetic("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN,
                        PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, 8, 0)),
                Optional.empty(), Optional.empty(), Duration.ofSeconds(1), List.of(),
                List.of("every captured step equals the E01 reference, field by field",
                        "the room's effective seed is the one the site derives from the global seed",
                        "no snapshot exists before the first advance"));
    }

    /** E03: two generated rooms of different sizes that repeat each other's local codes. */
    static Scenario e03() {
        return new Scenario("E03", "two unequal generated rooms sharing locations and unit codes",
                Suite.ORDINARY, GLOBAL_SEED,
                List.of(synthetic("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN,
                                PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, 8, 1),
                        synthetic("ROOM-02", DatacenterDataInputMode.POWER_DRIVEN,
                                PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, 4, 0)),
                Optional.empty(), Optional.empty(), Duration.ofSeconds(1), List.of(),
                List.of("the two rooms carry different effective seeds and different results",
                        "a location that both rooms install names two different servers",
                        "the site never averages air between rooms"));
    }

    /** E04: the external shape — two replayed rooms at three and two seconds, modes alternated. */
    static Scenario e04() {
        return new Scenario("E04", "two replayed rooms at different cadences, in both mode orders",
                Suite.ORDINARY, GLOBAL_SEED,
                List.of(replay("ROOM-01", DatacenterDataInputMode.POWER_DRIVEN,
                                DatacenterDataInputMode.UTILIZATION_DRIVEN, 8, 0, OFFSETS_3S, HOLD_3S),
                        replay("ROOM-02", DatacenterDataInputMode.UTILIZATION_DRIVEN,
                                DatacenterDataInputMode.UTILIZATION_DRIVEN, 8, 0, OFFSETS_2S, HOLD_2S)),
                Optional.of(START), Optional.of(12), Duration.ofSeconds(1), List.of(),
                List.of("each point selects the sample the independent oracle names",
                        "the two rooms fall out of step with each other as their cadences differ",
                        "the run ends after N confirmations and stays ACTIVE",
                        "the same scenario runs with the two modes exchanged"));
    }

    /** E05: a replayed room beside a generated one, against a control with no plan at all. */
    static Scenario e05() {
        return new Scenario("E05", "replay beside generation, against an independent control",
                Suite.ORDINARY, GLOBAL_SEED,
                List.of(replay("ROOM-01", DatacenterDataInputMode.POWER_DRIVEN,
                                DatacenterDataInputMode.UTILIZATION_DRIVEN, 8, 0, OFFSETS_3S, HOLD_3S),
                        synthetic("ROOM-02", DatacenterDataInputMode.UTILIZATION_DRIVEN,
                                PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, 8, 0)),
                Optional.of(START), Optional.of(6), Duration.ofSeconds(1),
                List.of("powerOffServer(ROOM-01, C01/R01/S01) before the first advance"),
                List.of("the generated room is identical to a control run with no plan and no order",
                        "the powered-off server keeps its observation and consumes nothing",
                        "its simulated power is zero while its observed power is not"));
    }

    /** E06: every admitted mode at once, including the granularities replay refuses. */
    static Scenario e06() {
        return new Scenario("E06", "all admitted modes in one site, replayed and generated",
                Suite.ORDINARY, GLOBAL_SEED,
                List.of(replay("ROOM-RU", DatacenterDataInputMode.UTILIZATION_DRIVEN,
                                DatacenterDataInputMode.UTILIZATION_DRIVEN, 8, 0, OFFSETS_3S, HOLD_3S),
                        replay("ROOM-RP", DatacenterDataInputMode.POWER_DRIVEN,
                                DatacenterDataInputMode.UTILIZATION_DRIVEN, 8, 0, OFFSETS_2S, HOLD_2S),
                        synthetic("ROOM-SR", DatacenterDataInputMode.POWER_DRIVEN,
                                PowerInputGranularity.RACK, TemperatureInputGranularity.RACK, 8, 0),
                        synthetic("ROOM-ST", DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                                PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, 8, 0),
                        synthetic("ROOM-SA", DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                                PowerInputGranularity.SERVER, TemperatureInputGranularity.AISLE, 8, 0)),
                Optional.of(START), Optional.of(6), Duration.ofSeconds(1), List.of(),
                List.of("a plan may mix replayed and generated rooms of every admitted kind",
                        "RACK power and TEMPERATURE_DRIVEN are generated, never replayed",
                        "every room keeps the granularities it declares"));
    }

    /**
     * E07: the two external workbooks and the real multi-room JSON.
     *
     * <p>Outside the ordinary suite on purpose: it is the one case whose inputs are files the
     * project does not produce, so a permanent test of it would make {@code mvn test} depend on
     * something outside the repository. An isolated harness drives it instead, and the permanent
     * suite covers the same obligations with resources the project generates itself.
     */
    static Scenario e07() {
        return new Scenario("E07", "the two external MS08 workbooks against the real site JSON",
                Suite.EXTERNAL, GLOBAL_SEED,
                List.of(replay("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN,
                                DatacenterDataInputMode.UTILIZATION_DRIVEN, 843, 40, OFFSETS_3S, HOLD_3S),
                        replay("ROOM-02", DatacenterDataInputMode.UTILIZATION_DRIVEN,
                                DatacenterDataInputMode.UTILIZATION_DRIVEN, 192, 0, OFFSETS_2S, HOLD_2S)),
                Optional.of(START), Optional.of(12), Duration.ofSeconds(1), List.of(),
                List.of("both workbooks validate against the real JSON with no diagnostic",
                        "the twelve selections match the distributed oracle exactly",
                        "the originals are byte-for-byte unchanged afterwards"));
    }

    /**
     * E08: the parameterised large site stage g drives.
     *
     * <p>Its dimensions are arguments rather than constants, so g can scale rooms, racks, servers
     * and points independently of the duration of a run, and it carries no {@code @Test}: the
     * ordinary suite never builds it. See {@link LargeSiteScenario}.
     */
    static Scenario e08() {
        return new Scenario("E08", "a parameterised large site, driven by the volume harness",
                Suite.EXTERNAL, GLOBAL_SEED,
                List.of(replay("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN,
                        DatacenterDataInputMode.UTILIZATION_DRIVEN, 8, 1, OFFSETS_3S, HOLD_3S)),
                Optional.of(START), Optional.of(12), Duration.ofSeconds(1), List.of(),
                List.of("the shape is the one LargeSiteScenario builds, with its dimensions free",
                        "it is never run by mvn test"));
    }

    /** The whole catalogue, in order. */
    static List<Scenario> all() {
        return List.of(e01(), e02(), e03(), e04(), e05(), e06(), e07(), e08());
    }

    /** The scenarios the ordinary Maven suite is expected to run. */
    static List<Scenario> ordinary() {
        return all().stream().filter(entry -> entry.suite() == Suite.ORDINARY).toList();
    }
}
