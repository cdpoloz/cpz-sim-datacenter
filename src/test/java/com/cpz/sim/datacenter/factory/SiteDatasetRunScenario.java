package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.RoomCode;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * A whole replaying run, written to real workbooks and ready to be coordinated.
 *
 * <p>Built on {@link SiteDatasetFixtures}: composition-ready rooms, observations generated with the
 * published rule, and a real {@code 0.1-proposed} workbook per replayed room written into a
 * temporary directory from the project's own template. Nothing is read from outside the project.
 *
 * @author CPZ
 */
final class SiteDatasetRunScenario {

    /** The common start of the fixtures. */
    static final Instant START = SiteDatasetFixtures.START;

    /** The coverage the generated workbooks declare. */
    static final Instant COVERAGE_END = START.plusSeconds(12);

    /** The sampling offsets and retention of the first room of the fixtures. */
    static final List<Integer> OFFSETS = List.of(0, 3, 6, 9);
    static final Duration HOLD = Duration.ofSeconds(3);
    static final Duration STEP = Duration.ofSeconds(1);
    static final long SEED = 1234L;

    private SiteDatasetRunScenario() {
        throw new AssertionError("SiteDatasetRunScenario is a static helper and is not instantiable");
    }

    /**
     * One room of a run.
     *
     * @param definition its declaration
     * @param workbook the file its observations were written to, or {@code null} when generated
     * @param source the entry the plan names it with
     */
    record Room(DatacenterDefinition definition, Path workbook, RoomDatasetSource source) {

        RoomCode code() {
            return new RoomCode(definition.layout().room().code());
        }
    }

    /** A room driven by a real workbook this method writes. */
    static Room replayed(Path directory, String code, DatacenterDataInputMode mode, double base)
            throws IOException {
        return replayed(directory, code, mode, base, OFFSETS, HOLD, rows -> { });
    }

    /** A room driven by a real workbook, with a chance to edit its rows before they are written. */
    static Room replayed(Path directory, String code, DatacenterDataInputMode mode, double base,
            List<Integer> offsets, Duration hold,
            Consumer<List<java.util.Map<String, Object>>> edit) throws IOException {
        DatacenterDefinition definition = SiteDatasetFixtures.compositionRoom(code, mode);
        CustomerDataset dataset = SiteDatasetFixtures.datasetFor(definition, "MS08-" + code, base,
                offsets, START, COVERAGE_END, edit);
        Path workbook = SiteDatasetFixtures.writeWorkbook(dataset,
                directory.resolve(code + "-" + System.nanoTime() + ".xlsx"));
        return new Room(definition, workbook, new ReplayRoomSource(mode, workbook,
                new RoomDatasetBinding("MS08-" + code, "CPZ-MS08", "v1", "P01"), hold));
    }

    /** A room that keeps generating its own inputs. */
    static Room generated(String code, DatacenterDataInputMode mode) {
        return new Room(SiteDatasetFixtures.compositionRoom(code, mode), null,
                new SyntheticRoomSource(mode));
    }

    static DatacenterSiteDefinition site(List<Room> rooms) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (Room room : rooms) scoped.add(new RoomScopedDatacenterDefinition(room.definition()));
        return new DatacenterSiteDefinition("Site", scoped);
    }

    static SiteDatasetPlan plan(List<Room> rooms, int points) {
        List<SiteDatasetPlan.RoomEntry> entries = new ArrayList<>();
        for (Room room : rooms)
            entries.add(new SiteDatasetPlan.RoomEntry(room.code(), room.source()));
        return SiteDatasetPlan.of(START, points, STEP, entries);
    }

    /** A coordinator over the run, with the defaults of a plain site. */
    static DatacenterSiteCoordinator coordinator(List<Room> rooms, int points) {
        return new DatacenterSiteCoordinator(site(rooms), STEP, RoomSeedPolicy.of(SEED),
                plan(rooms, points));
    }

    /** A coordinator over the run, with its own history and archive policies. */
    static DatacenterSiteCoordinator coordinator(List<Room> rooms, int points,
            SiteHistoryPolicy history, SiteArchivePolicy archive) {
        return new DatacenterSiteCoordinator(site(rooms), STEP, RoomSeedPolicy.of(SEED),
                plan(rooms, points), history, archive, SitePublicationObserver.NONE,
                SiteOperationObserver.NONE);
    }
}
