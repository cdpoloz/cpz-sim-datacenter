package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the archive notices on the way down, and who gets to hear about it.
 *
 * <p>Two of the three things that can go half-wrong cannot be provoked by arranging files - a disk
 * that is nearly full and a directory that refuses to be synchronised - so they are injected
 * through {@link SiteArchiveFileSystem}, the package's internal seam for exactly that.
 *
 * <p>The distinction the tests are about: a disk running out of room is <b>news</b>, and a
 * directory entry that could not be pushed to the device is a <b>promise the archive cannot
 * make</b>. The second one stops the tick from counting as durable.
 *
 * @author CPZ
 */
@Timeout(120)
class SiteArchiveWarningTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final long SEED = 20_261_222L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    @Test
    void tellsTheOwnerThatTheDestinationIsRunningOutOfRoom(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 2);
        Probe probe = new Probe();
        probe.usable = 1L;
        try (SiteDurableArchive archive = fixture.archive(directory.resolve("archive"), probe)) {
            fixture.feed(archive, 2);

            List<SiteArchiveWarning> warnings = archive.warnings();
            assertFalse(warnings.isEmpty(), "a nearly full disk must reach the owner");
            SiteArchiveWarning warning = warnings.get(0);
            assertEquals(SiteArchiveWarning.Kind.LOW_DISK_SPACE, warning.kind());
            assertFalse(warning.blocksDurability());
            assertTrue(warning.message().contains("never purges"));
            // News, not a failure: the tick is still durable and nothing was deleted.
            assertEquals(1L, archive.lastDurableTickIndex());
            assertTrue(archive.failure().isEmpty());
        }
    }

    @Test
    void saysSoWhenItCannotEvenAskHowMuchRoomIsLeft(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 2);
        Probe probe = new Probe();
        probe.spaceFails = true;
        try (SiteDurableArchive archive = fixture.archive(directory.resolve("archive"), probe)) {
            fixture.feed(archive, 2);

            assertEquals(List.of(SiteArchiveWarning.Kind.SPACE_UNREADABLE),
                    archive.warnings().stream().map(SiteArchiveWarning::kind).distinct().toList());
            assertFalse(archive.warnings().get(0).blocksDurability());
            assertEquals(1L, archive.lastDurableTickIndex());
        }
    }

    @Test
    void refusesToCallATickDurableWhenItsNameMightNotSurvive(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 2);
        Probe probe = new Probe();
        probe.syncFails = true;
        SiteDurableArchive archive = fixture.archive(directory.resolve("archive"), probe);
        fixture.feed(archive, 2);

        SiteArchiveWarning warning = archive.warnings().stream()
                .filter(SiteArchiveWarning::blocksDurability).findFirst().orElseThrow();
        assertEquals(SiteArchiveWarning.Kind.DIRECTORY_NOT_SYNCHRONISED, warning.kind());
        assertTrue(warning.message().contains("name may not be"));
        // The bytes are there and the promise is not, so the durable point does not move.
        assertEquals(0L, archive.lastDurableTickIndex());
        assertTrue(archive.failure().isEmpty(), "while the run is open this is a warning");
        assertEquals(0, archive.pendingCount());
        // Closing is where it stops being only a warning: the run cannot be left saying it is
        // durable when a name of it is still owed.
        assertThrows(SiteArchiveException.class, archive::close);
        assertTrue(archive.failure().isPresent());
    }

    @Test
    void movesTheDurablePointAgainOnceTheNamesAreSafe(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 3);
        Probe probe = new Probe();
        probe.syncFails = true;
        try (SiteDurableArchive archive = fixture.archive(directory.resolve("archive"), probe)) {
            fixture.feed(archive, 2);
            assertEquals(0L, archive.lastDurableTickIndex());

            probe.syncFails = false;
            archive.reserve();
            archive.publish(fixture.publications().get(2));
            archive.drain();

            assertEquals(2L, archive.lastDurableTickIndex(), "period 1 went down whole");
        }
    }

    @Test
    void keepsTheWarningWindowBoundedAndCountsWhatItLetGo(@TempDir Path directory) {
        int ticks = SiteDurableArchive.WARNING_WINDOW + 20;
        Fixture fixture = Fixture.of(directory, ticks);
        Probe probe = new Probe();
        probe.usable = 1L;
        try (SiteDurableArchive archive = fixture.archive(directory.resolve("archive"), probe)) {
            // Every tick closes a period here, so every tick warns: far more than the window holds.
            fixture.feed(archive, ticks);

            assertEquals(SiteDurableArchive.WARNING_WINDOW, archive.warnings().size());
            assertTrue(archive.droppedWarningCount() > 0L,
                    "the ones that were let go have to be counted, not forgotten");
            // Bounded means bounded: a run that warns for ever cannot grow a list for ever.
            assertTrue(archive.warnings().size() <= SiteDurableArchive.WARNING_WINDOW);
        }
    }

    @Test
    void saysNothingWhenThereIsNothingToSay(@TempDir Path directory) {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 2),
                SiteArchivePolicy.under(directory.resolve("archive"), MINUTE))) {
            for (int tick = 0; tick < 4; tick++) coordinator.step();
            coordinator.drainArchive();

            assertEquals(List.of(), coordinator.archiveWarnings());
            assertEquals(0L, coordinator.droppedArchiveWarningCount());
            assertEquals(3L, coordinator.lastDurableTickIndex());
        }
    }

    @Test
    void saysNothingAtAllWithTheArchiveOff(@TempDir Path directory) {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 2))) {
            for (int tick = 0; tick < 3; tick++) coordinator.step();

            assertEquals(List.of(), coordinator.archiveWarnings());
            assertEquals(0L, coordinator.droppedArchiveWarningCount());
        }
    }

    @Test
    void refusesAWarningWithNothingToSay() {
        assertThrows(IllegalArgumentException.class, () -> new SiteArchiveWarning(
                SiteArchiveWarning.Kind.LOW_DISK_SPACE, "  ", Optional.empty()));
        assertThrows(NullPointerException.class, () -> new SiteArchiveWarning(
                null, "something", Optional.empty()));
        assertTrue(SiteArchiveWarning.about(SiteArchiveWarning.Kind.DIRECTORY_NOT_SYNCHRONISED,
                "x", null).path().isEmpty());
    }

    // Helpers

    /** Answers the two file-system questions however the test needs them answered. */
    private static final class Probe implements SiteArchiveFileSystem {

        private volatile long usable = Long.MAX_VALUE;
        private volatile boolean spaceFails;
        private volatile boolean syncFails;

        @Override
        public long usableBytes(Path directory) throws IOException {
            if (spaceFails) throw new IOException("the file store would not say");
            return usable;
        }

        @Override
        public void syncDirectory(Path directory) throws IOException {
            if (syncFails) throw new IOException("this directory will not be synchronised");
        }
    }

    /**
     * One real run's publications, produced once with the archive off, so the archive under test
     * is fed exactly what a coordinator would hand it.
     */
    private record Fixture(DatacenterSiteDefinition site, List<DatacenterSiteSnapshot> publications) {

        private static Fixture of(Path directory, int ticks) {
            DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
            List<DatacenterSiteSnapshot> publications = new java.util.ArrayList<>(ticks);
            try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                    RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 1))) {
                for (int tick = 0; tick < ticks; tick++) {
                    coordinator.step();
                    publications.add(coordinator.lastSnapshot().orElseThrow());
                }
            }
            return new Fixture(site, List.copyOf(publications));
        }

        private SiteDurableArchive archive(Path root, Probe probe) {
            SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-warning");
            return new SiteDurableArchive(new SiteArchiveWriter(site, identity,
                    RoomSeedPolicy.of(SEED), SiteArchivePolicy.under(root, MINUTE), probe), 8);
        }

        private void feed(SiteDurableArchive archive, int count) {
            for (int index = 0; index < count; index++) {
                archive.reserve();
                archive.publish(publications.get(index));
            }
            archive.drain();
        }
    }
}
