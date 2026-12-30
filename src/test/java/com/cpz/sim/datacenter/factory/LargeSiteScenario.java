package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.CoolingConfigDefinition;
import com.cpz.sim.datacenter.config.definition.CoolingZoneConfigDefinition;
import com.cpz.sim.datacenter.config.definition.CoolingSystemOptionsDefinition;
import com.cpz.sim.datacenter.config.definition.CoolingZoneInfluenceConfigDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.ExhaustCoolingUnitConfigDefinition;
import com.cpz.sim.datacenter.config.definition.HotAisleDefinition;
import com.cpz.sim.datacenter.config.definition.RackCoolingConfigDefinition;
import com.cpz.sim.datacenter.config.definition.RackCoolingUnitConfigDefinition;
import com.cpz.sim.datacenter.config.definition.RackDefinition;
import com.cpz.sim.datacenter.config.definition.RoomAirTemperatureOptionsDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.definition.ServerModelDefinition;
import com.cpz.sim.datacenter.config.definition.SupplyCoolingUnitConfigDefinition;
import com.cpz.sim.datacenter.config.definition.TemperatureSystemOptionsDefinition;
import com.cpz.sim.datacenter.cooling.HeatRejectionDestination;
import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerRole;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * E08: a site whose dimensions are arguments, built for the volume harness of stage g.
 *
 * <p>Everything that can be scaled is scaled independently — rooms, columns, racks, slots, offline
 * servers, how often a workbook was sampled and how many points a plan has — so a measurement can
 * move one dimension and leave the rest alone. The number of rows in a workbook and the number of
 * points in a plan are two different things, and this keeps them two different arguments.
 *
 * <p><b>There is no {@code @Test} in this class, by design.</b> It is a builder that a harness
 * drives, so the ordinary Maven suite compiles it and never runs it, which is what D9 asks for.
 * Nothing here reads a file the project does not produce.
 *
 * <p>The composition is complete: room cooling with one zone per column, one supply and one exhaust
 * unit influencing every zone, dedicated rack cooling on the first rack of each column, coupled room
 * air and the temperature system. That is what makes a measurement of it a measurement of the real
 * thing rather than of an electrical skeleton.
 *
 * @author CPZ
 */
final class LargeSiteScenario {

    /** The model every generated server uses, rated as the composition room's own. */
    private static final String MODEL = "SRV-LARGE-001";
    private static final float IDLE_WATTS = 100.0f;
    private static final float MAX_WATTS = 300.0f;

    private LargeSiteScenario() {
        throw new AssertionError("LargeSiteScenario is a static helper and is not instantiable");
    }

    /**
     * The dimensions of one run.
     *
     * @param rooms how many rooms the site declares
     * @param columnsPerRoom how many columns each room has
     * @param racksPerColumn how many racks stand in each column
     * @param slotsPerRack how many slots each rack has, one installed server each
     * @param offlinePerRoom how many servers of each room are installed {@code OFFLINE}
     * @param points {@code N}, how many points a plan has
     * @param step {@code Δ}, the step the site advances with
     * @param sampleInterval how far apart the observations of a workbook are
     * @param hold how long one observation stays usable, exclusive
     * @param startUtc {@code S}, the first instant the grid asks for
     */
    record Dimensions(
            int rooms,
            int columnsPerRoom,
            int racksPerColumn,
            int slotsPerRack,
            int offlinePerRoom,
            int points,
            Duration step,
            Duration sampleInterval,
            Duration hold,
            Instant startUtc
    ) {

        Dimensions {
            Objects.requireNonNull(step, "step cannot be null");
            Objects.requireNonNull(sampleInterval, "sampleInterval cannot be null");
            Objects.requireNonNull(hold, "hold cannot be null");
            Objects.requireNonNull(startUtc, "startUtc cannot be null");
            if (rooms < 1 || columnsPerRoom < 1 || racksPerColumn < 1 || slotsPerRack < 1)
                throw new IllegalArgumentException("every dimension must be at least one");
            if (points < 1) throw new IllegalArgumentException("points must be at least one");
            if (step.isZero() || step.isNegative())
                throw new IllegalArgumentException("step must be positive");
            if (sampleInterval.isZero() || sampleInterval.isNegative())
                throw new IllegalArgumentException("sampleInterval must be positive");
            if (hold.isZero() || hold.isNegative())
                throw new IllegalArgumentException("hold must be positive");
            if (offlinePerRoom < 0 || offlinePerRoom >= columnsPerRoom * racksPerColumn * slotsPerRack)
                throw new IllegalArgumentException("offlinePerRoom must leave somebody online");
            // A hold shorter than the sampling interval leaves gaps the grid cannot cross, so the
            // scenario would be refused in preparation rather than measured.
            if (hold.compareTo(sampleInterval) <= 0)
                throw new IllegalArgumentException("hold must exceed the sampling interval, or the "
                        + "grid is not coverable: hold=" + hold + " interval=" + sampleInterval);
        }

        /** How many servers one room installs. */
        int serversPerRoom() {
            return columnsPerRoom * racksPerColumn * slotsPerRack;
        }

        /** How many servers the whole site installs. */
        int installed() {
            return rooms * serversPerRoom();
        }

        /** The instant the grid's last point asks for. */
        Instant lastQuery() {
            return startUtc.plus(step.multipliedBy(points - 1L));
        }

        /**
         * How many samples each server needs for the whole grid to be answerable.
         *
         * <p>One more than the number of whole intervals up to the last point, so the last point is
         * answered by a sample at or before it and never by one that does not exist.
         */
        int samplesPerServer() {
            long span = Duration.between(startUtc, lastQuery()).toNanos();
            return (int) (span / sampleInterval.toNanos()) + 1;
        }

        /** The offsets, in whole seconds, the workbooks are sampled at. */
        List<Integer> offsetSeconds() {
            List<Integer> offsets = new ArrayList<>(samplesPerServer());
            for (int index = 0; index < samplesPerServer(); index++)
                offsets.add((int) sampleInterval.multipliedBy(index).toSeconds());
            return List.copyOf(offsets);
        }

        /** The instant coverage closes before: one sampling interval past the last sample. */
        Instant coverageEndExclusive() {
            return startUtc.plus(sampleInterval.multipliedBy(samplesPerServer()));
        }

        /** How many observation rows one room's workbook holds. */
        int rowsPerRoom() {
            return serversPerRoom() * samplesPerServer();
        }

        /** How many observation rows the whole run holds. */
        int rows() {
            return rooms * rowsPerRoom();
        }

        /** A one-line description for a measurement log. */
        String describe() {
            return String.format(Locale.ROOT,
                    "rooms=%d columns=%d racks=%d slots=%d installed=%d offline/room=%d points=%d "
                            + "step=%s interval=%s hold=%s samples/server=%d rows=%d",
                    rooms, columnsPerRoom, racksPerColumn, slotsPerRack, installed(),
                    offlinePerRoom, points, step, sampleInterval, hold, samplesPerServer(), rows());
        }
    }

    /** The code of room {@code index}, from zero. */
    static String roomCode(int index) {
        return String.format(Locale.ROOT, "ROOM-%02d", index + 1);
    }

    private static String column(int index) {
        return String.format(Locale.ROOT, "C%02d", index + 1);
    }

    private static String rack(int column, int rack) {
        return String.format(Locale.ROOT, "R%02d-%02d", column + 1, rack + 1);
    }

    private static String slot(int index) {
        return String.format(Locale.ROOT, "S%02d", index + 1);
    }

    /**
     * One room of the scenario, with the whole productive composition.
     *
     * <p>The first {@code offlinePerRoom} servers of the room, in declaration order, are installed
     * {@code OFFLINE}: the harness therefore always has observations for servers that consume
     * nothing, which is the case a volume run must not quietly skip.
     *
     * @param dimensions the dimensions of the run
     * @param index which room, from zero
     * @param mode the mode this room declares and runs with
     * @return the declaration
     */
    static DatacenterDefinition room(Dimensions dimensions, int index, DatacenterDataInputMode mode) {
        Objects.requireNonNull(dimensions, "dimensions cannot be null");
        Objects.requireNonNull(mode, "mode cannot be null");
        String code = roomCode(index);

        List<RackDefinition> racks = new ArrayList<>();
        List<HotAisleDefinition> aisles = new ArrayList<>();
        List<CoolingZoneConfigDefinition> zones = new ArrayList<>();
        List<CoolingZoneInfluenceConfigDefinition> influences = new ArrayList<>();
        List<RackCoolingUnitConfigDefinition> rackCooling = new ArrayList<>();
        List<ServerDefinition> servers = new ArrayList<>();
        List<String> slots = new ArrayList<>();
        for (int slot = 0; slot < dimensions.slotsPerRack(); slot++) slots.add(slot(slot));

        int placed = 0;
        for (int columnIndex = 0; columnIndex < dimensions.columnsPerRoom(); columnIndex++) {
            String column = column(columnIndex);
            List<String> rackCodes = new ArrayList<>();
            for (int rackIndex = 0; rackIndex < dimensions.racksPerColumn(); rackIndex++) {
                String rackCode = rack(columnIndex, rackIndex);
                rackCodes.add(rackCode);
                racks.add(new RackDefinition(rackCode, column, "ROW-" + rackCode, slots));
                for (String slot : slots) {
                    boolean offline = placed < dimensions.offlinePerRoom();
                    servers.add(new ServerDefinition(column, rackCode, slot, MODEL,
                            offline ? HardwareStatus.OFFLINE.name() : "OK",
                            ServerRole.GENERAL_PURPOSE, 1.0f));
                    placed++;
                }
            }
            aisles.add(new HotAisleDefinition("HA" + column, List.of(column)));
            zones.add(new CoolingZoneConfigDefinition("ZONE-" + column, List.of(column), rackCodes));
            influences.add(new CoolingZoneInfluenceConfigDefinition("ZONE-" + column,
                    1.0 / dimensions.columnsPerRoom()));
            // One dedicated unit per column, on its first rack, so rack cooling is exercised and
            // its power is counted exactly once.
            rackCooling.add(new RackCoolingUnitConfigDefinition("RACK-COOLING-" + column,
                    column, rackCodes.getFirst(), 24.0, 10_000.0, 50.0, 0.3, 4_000.0, 18.0,
                    1_000.0, HeatRejectionDestination.ROOM, true));
        }

        CoolingConfigDefinition cooling = new CoolingConfigDefinition(zones,
                List.of(new SupplyCoolingUnitConfigDefinition("SUPPLY-01", 2.0, 4_000.0,
                        20_000.0 * dimensions.columnsPerRoom(), 18.0, influences, true)),
                List.of(new ExhaustCoolingUnitConfigDefinition("EXHAUST-01", 2.0, 1_000.0,
                        influences, true)),
                new CoolingSystemOptionsDefinition(1.204, 1005.0, 24.0, 0.95, 0.1, 1_000.0, 300.0));

        return new DatacenterDefinition("Large " + code,
                new DatacenterLayoutDefinition(new RoomDefinition(code, "Room " + code), aisles, racks),
                List.of(new ServerModelDefinition(MODEL, "CPZ", "Large model", IDLE_WATTS, MAX_WATTS)),
                servers,
                new TemperatureSystemOptionsDefinition(24.0, 24.0, 10_000.0, 10.0),
                null, cooling, mode, PowerInputGranularity.SERVER,
                TemperatureInputGranularity.RACK,
                new RoomAirTemperatureOptionsDefinition(24.0, 40_000_000.0, 24.0, 1_500.0),
                new RackCoolingConfigDefinition(1.204, 1005.0, rackCooling), null);
    }

    /** The whole site, in declared order. */
    static DatacenterSiteDefinition site(Dimensions dimensions, DatacenterDataInputMode mode) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (int index = 0; index < dimensions.rooms(); index++)
            scoped.add(new RoomScopedDatacenterDefinition(room(dimensions, index, mode)));
        return new DatacenterSiteDefinition("Large site", scoped);
    }

    /**
     * How many samples the series runs through before it repeats.
     *
     * <p>Chosen with the ceiling in mind rather than for roundness. The binding constraint is not
     * the fraction but the <b>power</b>: the rule records {@code idle + (max - idle) · (u + 0.05)},
     * so a fraction above {@code 0.95} asks for more watts than the model is rated for, and the
     * validator refuses it — correctly — as exceeding the configured maximum. With a cycle of
     * {@value} the sample term reaches {@code 3 × 14 = 42} hundredths.
     */
    static final int SAMPLE_CYCLE = 15;

    /** How many distinct fraction bases the rooms cycle through, {@code 20} to {@code 35}. */
    static final int BASE_CYCLE = 4;

    /**
     * The fraction base of one room, cycled so that any number of rooms stays inside the range.
     *
     * <p>The ceiling is {@code 35 + 13 + 42 = 90} hundredths, which records
     * {@code 100 + 200 × 0.95 = 290 W} against a {@code 300 W} rating. Letting the base grow with
     * the room index without bound was the second half of the MS09g.1 defect: it held for three
     * rooms and refused the fourth.
     *
     * @param index the room's position, from zero
     * @return its fraction base, in hundredths
     */
    static double baseOf(int index) {
        return 20 + 5.0 * (index % BASE_CYCLE);
    }

    /**
     * The published generating rule, wrapped so that it stays inside the admitted range.
     *
     * <p>The rule is {@code u = (base + j % 14 + 3m) / 100}. It is written for the twelve-point
     * scenario of MS08 and it passes {@code 1.0} at about the twenty-seventh sample, where a
     * recorded fraction is refused — correctly — as outside its declared unit, and the recorded
     * power with it. A shape whose whole purpose is to scale the number of points therefore cannot
     * use it unchanged.
     *
     * <p>Wrapping the sample index every {@value #SAMPLE_CYCLE} samples, and the room base every
     * {@value #BASE_CYCLE} rooms, keeps the series varying from point to point and inside
     * {@code [0.20, 0.90]} for any number of points and any number of rooms, and preserves the
     * deliberate gap of {@code 0.05} between the recorded fraction and the recorded power, so an
     * observation served as an estimate is still visible. Within one cycle it is the published
     * rule exactly.
     *
     * @param base the fraction base of the room
     * @param serverIndex the index of the server in declaration order, from zero
     * @param sampleIndex the index of the sample, from zero and unbounded
     * @return the recorded fraction
     */
    static double boundedUtilization(double base, int serverIndex, int sampleIndex) {
        return SiteDatasetFixtures.utilization(base, serverIndex, sampleIndex % SAMPLE_CYCLE);
    }

    /** The recorded power of one observation of this shape, from its single model's ratings. */
    static double boundedWatts(double utilization) {
        return SiteDatasetFixtures.watts(IDLE_WATTS, MAX_WATTS, utilization);
    }

    /**
     * Rewrites generated rows with the bounded rule, in the order the fixtures generate them.
     *
     * @param rows the mutable rows, server by server and sample by sample
     * @param base the fraction base of the room
     * @param samplesPerServer how many samples each server carries
     */
    static void applyBoundedSeries(List<Map<String, Object>> rows, double base,
            int samplesPerServer) {
        for (int index = 0; index < rows.size(); index++) {
            double utilization = boundedUtilization(base, index / samplesPerServer,
                    index % samplesPerServer);
            rows.get(index).put("utilizationFraction", utilization);
            rows.get(index).put("electricalPowerWatts", boundedWatts(utilization));
        }
    }

    /** The observations of one room, generated with the bounded rule. */
    static CustomerDataset dataset(Dimensions dimensions, int index, DatacenterDataInputMode mode) {
        DatacenterDefinition definition = room(dimensions, index, mode);
        double base = baseOf(index);
        return SiteDatasetFixtures.datasetFor(definition, "MS09-" + roomCode(index), base,
                dimensions.offsetSeconds(), dimensions.startUtc(),
                dimensions.coverageEndExclusive(),
                rows -> applyBoundedSeries(rows, base, dimensions.samplesPerServer()));
    }

    /**
     * Writes one real {@code 0.1-proposed} workbook per room into a directory of the caller's own.
     *
     * @param dimensions the dimensions of the run
     * @param mode the mode every room declares and runs with
     * @param directory where to write; the caller owns and removes it
     * @return the workbooks, by room code, in declared order
     *
     * @throws IOException if the template cannot be read or a workbook written
     */
    static Map<RoomCode, Path> writeWorkbooks(Dimensions dimensions, DatacenterDataInputMode mode,
            Path directory) throws IOException {
        Objects.requireNonNull(directory, "directory cannot be null");
        Map<RoomCode, Path> written = new LinkedHashMap<>();
        for (int index = 0; index < dimensions.rooms(); index++) {
            Path workbook = directory.resolve(roomCode(index) + ".xlsx");
            SiteDatasetFixtures.writeWorkbook(dataset(dimensions, index, mode), workbook);
            written.put(new RoomCode(roomCode(index)), workbook);
        }
        return Map.copyOf(written);
    }

    /** The plan that replays every room of the site from the workbooks just written. */
    static SiteDatasetPlan plan(Dimensions dimensions, DatacenterDataInputMode mode,
            Map<RoomCode, Path> workbooks) {
        List<SiteDatasetPlan.RoomEntry> entries = new ArrayList<>();
        for (int index = 0; index < dimensions.rooms(); index++) {
            RoomCode code = new RoomCode(roomCode(index));
            Path workbook = Objects.requireNonNull(workbooks.get(code),
                    () -> "no workbook was written for " + code);
            entries.add(new SiteDatasetPlan.RoomEntry(code, new ReplayRoomSource(mode, workbook,
                    new RoomDatasetBinding("MS09-" + roomCode(index), "CPZ-MS08", "v1", "P01"),
                    dimensions.hold())));
        }
        return SiteDatasetPlan.of(dimensions.startUtc(), dimensions.points(), dimensions.step(),
                entries);
    }

    /** The site with no plan at all, which is the route the synthetic measurements take. */
    static DatacenterSiteDefinition syntheticSite(Dimensions dimensions) {
        return site(dimensions, DatacenterDataInputMode.UTILIZATION_DRIVEN);
    }
}
