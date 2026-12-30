package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.history.StepSnapshotDump;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MS09d.1: a finished replay plan refuses every targeted order, and changes nothing refusing it.
 *
 * <p>This is D5. A run whose plan is complete is still {@code ACTIVE}, open and healthy — there is
 * no fourth state — but it will never confirm another tick, so an order given to it could never
 * become visible: the next confirmed tick that would carry its effect does not exist. Carrying the
 * change out anyway would mutate a site whose published pair can no longer move, leaving the entity
 * in a state no capture ever recorded and no query can report.
 *
 * <p>So the end of a plan joins the conditions under which a site cannot accept work, and it is
 * reported with the reason those conditions already use, {@link SiteOperationReason#SITE_NOT_OPERABLE}:
 * the site did not consult the request, and says so. The refusal happens <b>before</b> the room and
 * the entity are looked up, so an order naming a room that does not exist comes back with the same
 * reason rather than with {@code UNKNOWN_ROOM} — the site never looked.
 *
 * <p>What stays untouched is the rest of the contract: reading, closing, {@code retryArchive()} and
 * {@code restart()} all go on working, and a restart opens a run that accepts orders again.
 *
 * @author CPZ
 */
class SitePlanEndOperationTest {

    @TempDir
    Path temporary;

    private static final Instant START = ScenarioCatalog.START;
    private static final Duration STEP = Duration.ofSeconds(1);
    private static final long SEED = ScenarioCatalog.GLOBAL_SEED;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    /** Entities the composition room declares, which is what the fixtures build every room from. */
    private static final String ROOM_UNIT = "SUPPLY-01";
    private static final String RACK_UNIT = "RACK-COOLING-C01-R01";
    private static final ServerLocation SERVER = new ServerLocation("C01", "R01", "S01");

    private static List<SiteOperationMatrix> orders() {
        return SiteOperationMatrix.all(ROOM_UNIT, RACK_UNIT, SERVER);
    }

    // ------------------------------------------------------------------ fixtures

    private record Room(DatacenterDefinition definition, RoomDatasetSource source) {
        RoomCode code() {
            return new RoomCode(definition.layout().room().code());
        }
    }

    private Room replayed(String code) throws IOException {
        DatacenterDefinition definition = SiteDatasetFixtures.compositionRoom(code,
                DatacenterDataInputMode.UTILIZATION_DRIVEN);
        CustomerDataset dataset = SiteDatasetFixtures.datasetFor(definition, "MS09-" + code, 20,
                ScenarioCatalog.OFFSETS_3S, START, START.plusSeconds(12), rows -> { });
        Path workbook = SiteDatasetFixtures.writeWorkbook(dataset,
                temporary.resolve(code + "-" + System.nanoTime() + ".xlsx"));
        return new Room(definition, new ReplayRoomSource(
                DatacenterDataInputMode.UTILIZATION_DRIVEN, workbook,
                new RoomDatasetBinding("MS09-" + code, "CPZ-MS08", "v1", "P01"),
                ScenarioCatalog.HOLD_3S));
    }

    private static Room generated(String code) {
        return new Room(SiteDatasetFixtures.compositionRoom(code,
                DatacenterDataInputMode.UTILIZATION_DRIVEN),
                new SyntheticRoomSource(DatacenterDataInputMode.UTILIZATION_DRIVEN));
    }

    private static DatacenterSiteCoordinator coordinator(List<Room> rooms, int points) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        List<SiteDatasetPlan.RoomEntry> entries = new ArrayList<>();
        for (Room room : rooms) {
            scoped.add(new RoomScopedDatacenterDefinition(room.definition()));
            entries.add(new SiteDatasetPlan.RoomEntry(room.code(), room.source()));
        }
        return new DatacenterSiteCoordinator(new DatacenterSiteDefinition("Site", scoped), STEP,
                RoomSeedPolicy.of(SEED), SiteDatasetPlan.of(START, points, STEP, entries));
    }

    /** Everything a finished run publishes, so a refusal can be shown to have moved none of it. */
    private record Published(DatacenterSiteCoordinator.State state, long tick,
            DatacenterSiteSnapshot snapshot, String dump, SiteDatasetTrace trace, int fullSize) {

        static Published of(DatacenterSiteCoordinator site, RoomCode room) {
            DatacenterSiteSnapshot snapshot = site.lastSnapshot().orElseThrow();
            return new Published(site.state(), site.lastCompletedTick().index(), snapshot,
                    StepSnapshotDump.of(snapshot.findRoom(room).orElseThrow()),
                    site.trace(room, SERVER, site.lastCompletedTick().index()).orElse(null),
                    site.history().fullSize());
        }

        void assertUnchanged(DatacenterSiteCoordinator site, RoomCode room, String where) {
            assertEquals(state, site.state(), where + ": state");
            assertEquals(tick, site.lastCompletedTick().index(), where + ": last completed tick");
            assertSame(snapshot, site.lastSnapshot().orElseThrow(), where + ": published snapshot");
            assertEquals(dump, StepSnapshotDump.of(site.lastSnapshot().orElseThrow()
                    .findRoom(room).orElseThrow()), where + ": the capture itself");
            assertEquals(trace, site.trace(room, SERVER, tick).orElse(null), where + ": trace");
            assertEquals(fullSize, site.history().fullSize(), where + ": history");
            assertTrue(site.lastFailure().isEmpty(), where + ": no advance diagnosis");
            assertTrue(site.lastOperationFailure().isEmpty(), where + ": no operation diagnosis");
            assertTrue(site.lastRestartFailure().isEmpty(), where + ": no restart diagnosis");
        }
    }

    // ------------------------------------------------------------------ the rule

    /**
     * Every one of the seven invocations of the five orders is refused once the plan is finished.
     *
     * <p>Driven from {@link SiteOperationMatrix} rather than written out order by order, so an
     * order added later cannot escape the rule by not being mentioned here.
     */
    @Test
    void everyOrderIsRefusedOnceThePlanHasFinished() throws IOException {
        for (SiteOperationMatrix order : orders()) {
            try (DatacenterSiteCoordinator site = coordinator(List.of(replayed("ROOM-01")), 4)) {
                for (int point = 1; point <= 4; point++) site.step();
                assertTrue(site.planCompleted(), order.name());
                assertEquals(DatacenterSiteCoordinator.State.ACTIVE, site.state(), order.name());
                Published before = Published.of(site, ROOM_01);

                SiteOperationRejection rejection = assertThrows(SiteOperationRejectedException.class,
                        () -> order.run(site, ROOM_01), order.name()).rejection();

                assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejection.reason(),
                        order.name() + ": the reason of the common guards, reused");
                // The refusal carries the request back, unchanged and whole.
                order.assertEchoes(rejection, ROOM_01);
                before.assertUnchanged(site, ROOM_01, order.name());
            }
        }
    }

    /** The state is checked before the room is, so an unknown room gets the same reason. */
    @Test
    void theStateIsCheckedBeforeTheRoomAndBeforeTheEntity() throws IOException {
        RoomCode unknown = new RoomCode("NO-SUCH-ROOM");
        for (SiteOperationMatrix order : orders()) {
            try (DatacenterSiteCoordinator site = coordinator(List.of(replayed("ROOM-01")), 2)) {
                site.step();
                site.step();
                assertTrue(site.planCompleted());
                Published before = Published.of(site, ROOM_01);

                // An unknown room: the site must not reveal that it does not exist, because it
                // never looked it up.
                SiteOperationRejection byRoom = assertThrows(SiteOperationRejectedException.class,
                        () -> order.run(site, unknown), order.name()).rejection();
                assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, byRoom.reason(),
                        order.name() + " on an unknown room");
                order.assertEchoes(byRoom, unknown);

                // A missing entity: the same, rather than MISSING_ARGUMENT.
                SiteOperationRejection byEntity = assertThrows(SiteOperationRejectedException.class,
                        () -> order.runWithoutEntity(site, ROOM_01), order.name()).rejection();
                assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, byEntity.reason(),
                        order.name() + " with no entity");

                before.assertUnchanged(site, ROOM_01, order.name());
            }
        }
    }

    /** A plan of one point is finished after one confirmation, and refuses from there on. */
    @Test
    void aPlanOfOnePointRefusesAfterItsOnlyConfirmation() throws IOException {
        try (DatacenterSiteCoordinator site = coordinator(List.of(replayed("ROOM-01")), 1)) {
            // Before the first tick a site at the origin is at rest and accepts work.
            for (SiteOperationMatrix order : SiteOperationMatrix.accepted(ROOM_UNIT, RACK_UNIT,
                    SERVER))
                order.run(site, ROOM_01);
            assertFalse(site.planCompleted(), "nothing has been confirmed yet");

            site.step();
            assertTrue(site.planCompleted());
            Published before = Published.of(site, ROOM_01);
            for (SiteOperationMatrix order : orders()) {
                assertEquals(SiteOperationReason.SITE_NOT_OPERABLE,
                        assertThrows(SiteOperationRejectedException.class,
                                () -> order.run(site, ROOM_01)).rejection().reason(), order.name());
                before.assertUnchanged(site, ROOM_01, order.name());
            }
        }
    }

    /** Up to the last confirmation the orders are accepted; the penultimate point still works. */
    @ParameterizedTest
    @ValueSource(ints = {2, 3, 6})
    void theOrdersAreStillAcceptedAtThePenultimatePoint(int points) throws IOException {
        try (DatacenterSiteCoordinator site = coordinator(List.of(replayed("ROOM-01")), points)) {
            for (int point = 1; point < points; point++) site.step();
            assertFalse(site.planCompleted(), "one point is still to come");

            // All of them are accepted here, and the last one takes effect on the final tick.
            for (SiteOperationMatrix order : SiteOperationMatrix.accepted(ROOM_UNIT, RACK_UNIT,
                    SERVER))
                order.run(site, ROOM_01);
            site.step();
            assertTrue(site.planCompleted());
            assertEquals(points, site.lastCompletedTick().index());
        }
    }

    /** A mixed plan ends for the whole site, including the room that generates its own inputs. */
    @Test
    void aMixedPlanRefusesOrdersOnItsGeneratedRoomToo() throws IOException {
        try (DatacenterSiteCoordinator site = coordinator(
                List.of(replayed("ROOM-01"), generated("ROOM-02")), 3)) {
            for (int point = 1; point <= 3; point++) site.step();
            assertTrue(site.planCompleted());

            for (RoomCode room : List.of(ROOM_01, ROOM_02)) {
                Published before = Published.of(site, room);
                for (SiteOperationMatrix order : orders()) {
                    assertEquals(SiteOperationReason.SITE_NOT_OPERABLE,
                            assertThrows(SiteOperationRejectedException.class,
                                    () -> order.run(site, room)).rejection().reason(),
                            order.name() + " on " + room.value());
                    before.assertUnchanged(site, room, order.name() + " on " + room.value());
                }
            }
        }
    }

    /** A run with no plan is never finished, so nothing here applies to it. */
    @Test
    void aRunWithNoPlanGoesOnAcceptingOrdersForever() {
        DatacenterSiteDefinition site = new DatacenterSiteDefinition("Site",
                List.of(new RoomScopedDatacenterDefinition(SiteDatasetFixtures.compositionRoom(
                        "ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN))));
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, STEP,
                RoomSeedPolicy.of(SEED))) {
            for (int tick = 1; tick <= 8; tick++) {
                coordinator.step();
                assertFalse(coordinator.planCompleted(),
                        "nothing bounds how far a site with no plan may be advanced");
            }
            for (SiteOperationMatrix order : SiteOperationMatrix.accepted(ROOM_UNIT, RACK_UNIT,
                    SERVER))
                order.run(coordinator, ROOM_01);
            coordinator.step();
            assertEquals(9L, coordinator.lastCompletedTick().index());
        }
    }

    // ------------------------------------------------------------------ what is not blocked

    /** Reading, closing, retrying the archive and restarting all go on working. */
    @Test
    void theEndOfAPlanBlocksOrdersAndNothingElse() throws IOException {
        try (DatacenterSiteCoordinator site = coordinator(List.of(replayed("ROOM-01")), 3)) {
            for (int point = 1; point <= 3; point++) site.step();
            assertTrue(site.planCompleted());
            Published before = Published.of(site, ROOM_01);

            // Reading.
            assertTrue(site.history().siteSeries(SiteHistoryQuery.between(1, 3)).samples().size() > 0);
            assertTrue(site.trace(ROOM_01, SERVER, 1).isPresent());
            assertTrue(site.lastSnapshot().isPresent());
            // Retrying an archive nobody turned on is a no-op, and it is not refused.
            site.retryArchive();
            before.assertUnchanged(site, ROOM_01, "after reading and retryArchive");

            // Restarting: a new run, which accepts orders again.
            site.restart();
            assertEquals(DatacenterSiteCoordinator.State.READY, site.state());
            assertFalse(site.planCompleted(), "a rebuilt run has confirmed nothing");
            for (SiteOperationMatrix order : SiteOperationMatrix.accepted(ROOM_UNIT, RACK_UNIT,
                    SERVER))
                order.run(site, ROOM_01);
            assertEquals(1L, site.step().index());

            // And closing.
            site.close();
            for (SiteOperationMatrix order : orders())
                assertEquals(SiteOperationReason.SITE_NOT_OPERABLE,
                        assertThrows(SiteOperationRejectedException.class,
                                () -> order.run(site, ROOM_01)).rejection().reason(), order.name());
        }
    }

    /** Asking again changes nothing again: the refusal is idempotent and records no attempt. */
    @Test
    void refusingTheSameOrderManyTimesChangesNothingEachTime() throws IOException {
        try (DatacenterSiteCoordinator site = coordinator(List.of(replayed("ROOM-01")), 2)) {
            site.step();
            site.step();
            Published before = Published.of(site, ROOM_01);
            for (int attempt = 0; attempt < 5; attempt++)
                for (SiteOperationMatrix order : orders()) {
                    assertThrows(SiteOperationRejectedException.class,
                            () -> order.run(site, ROOM_01));
                    before.assertUnchanged(site, ROOM_01, order.name() + " attempt " + attempt);
                }
            // And step still refuses the way it always did, without a diagnosis of its own.
            assertThrows(IllegalStateException.class, site::step);
            before.assertUnchanged(site, ROOM_01, "after a refused step");
        }
    }
}
