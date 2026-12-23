package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The format itself: text, periods and paths, with no file in sight.
 *
 * @author CPZ
 */
class SiteArchiveFormatTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final Duration HOUR = Duration.ofHours(1);

    // Text

    @Test
    void readsBackEveryFieldItWrote() {
        List<String> fields = List.of(
                "plain",
                "",
                "with,comma",
                "with\"quote",
                "\"leading quote",
                "with\nnewline",
                "with\r\ncrlf",
                " padded ",
                "unicode: sala ñ ±",
                "a;b;c");

        assertEquals(fields, SiteArchiveText.fields(SiteArchiveText.line(fields)));
    }

    @Test
    void keepsTheEmptyStringApartFromTheEmptyList() {
        assertEquals(List.of(), SiteArchiveText.parseList(""));
        assertEquals(List.of("ONE"), SiteArchiveText.parseList("ONE"));
        assertEquals(List.of("ONE", "TWO"), SiteArchiveText.parseList("ONE;TWO"));
        assertEquals("", SiteArchiveText.list(List.of()));
        assertEquals("ONE;TWO", SiteArchiveText.list(List.of("ONE", "TWO")));
        // A list element may never hold the separator, because nothing could put it back together.
        assertThrows(IllegalArgumentException.class,
                () -> SiteArchiveText.list(List.of("ONE;TWO")));
    }

    @Test
    void readsBackEveryDoubleBitForBit() {
        double[] values = {
                0.0, -0.0, 1.0, -1.0, 0.1, 1.0 / 3.0, Math.PI,
                Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                Double.MIN_VALUE, Double.MAX_VALUE, -Double.MIN_NORMAL,
                1.0e-320, 123456.789012345, 9.007199254740993e15};

        for (double value : values) {
            double back = SiteArchiveText.parseNumber(SiteArchiveText.number(value));
            assertEquals(Double.doubleToRawLongBits(value), Double.doubleToRawLongBits(back),
                    "lost " + value);
        }
        // Zero and the absence a NaN stands for are two different texts and stay two.
        assertEquals("0.0", SiteArchiveText.number(0.0));
        assertEquals("NaN", SiteArchiveText.number(Double.NaN));
        assertNotEquals(SiteArchiveText.number(0.0), SiteArchiveText.number(-0.0));
    }

    @Test
    void refusesTextThatIsNotWhatItClaims() {
        assertThrows(IllegalArgumentException.class, () -> SiteArchiveText.parseNumber("x"));
        assertThrows(IllegalArgumentException.class, () -> SiteArchiveText.parseWhole("1.5"));
        assertThrows(IllegalArgumentException.class, () -> SiteArchiveText.parseFlag("TRUE"));
        assertThrows(IllegalArgumentException.class, () -> SiteArchiveText.parseFlag(""));
        assertThrows(IllegalArgumentException.class, () -> SiteArchiveText.fields("\"never closed"));
    }

    // The schema

    @Test
    void describesEverySectionWithUniqueColumns() {
        int total = 0;
        for (SiteArchiveSchema.Section section : SiteArchiveSchema.Section.values()) {
            List<String> names = section.columns().stream()
                    .map(SiteArchiveSchema.Column::name).toList();
            assertEquals(names.size(), names.stream().distinct().count(),
                    section.sectionName() + " repeats a column name");
            assertEquals(section, SiteArchiveSchema.Section.byName(section.sectionName())
                    .orElseThrow());
            assertTrue(section.indexOf(names.get(0)).isPresent());
            assertTrue(section.indexOf("no-such-column").isEmpty());
            total += section.width();
        }
        assertEquals(total, SiteArchiveSchema.columnCount());
        assertEquals(1, SiteArchiveSchema.VERSION);
        assertTrue(SiteArchiveSchema.Section.byName("nope").isEmpty());
    }

    @Test
    void refusesARowOfTheWrongWidth() {
        SiteArchiveSchema.Section section = SiteArchiveSchema.Section.RACK_TICK;
        List<String> tooFew = List.of("1", "C01");

        assertThrows(IllegalArgumentException.class, () -> new SiteArchiveRow(section, tooFew));
    }

    // Periods

    @Test
    void putsTheTickOnTheBoundaryInThePeriodItCloses() {
        assertEquals(0L, SiteArchivePeriod.indexOf(MINUTE.multipliedBy(1), HOUR));
        assertEquals(0L, SiteArchivePeriod.indexOf(MINUTE.multipliedBy(59), HOUR));
        // Tick 60 closes hour 0. Dividing 60 by 60 would send it to hour 1 and find nothing there.
        assertEquals(0L, SiteArchivePeriod.indexOf(MINUTE.multipliedBy(60), HOUR));
        assertEquals(1L, SiteArchivePeriod.indexOf(MINUTE.multipliedBy(61), HOUR));
        assertEquals(1L, SiteArchivePeriod.indexOf(MINUTE.multipliedBy(120), HOUR));
        assertEquals(2L, SiteArchivePeriod.indexOf(MINUTE.multipliedBy(121), HOUR));
        assertEquals(Duration.ZERO, SiteArchivePeriod.startOf(0L, HOUR));
        assertEquals(HOUR, SiteArchivePeriod.endOf(0L, HOUR));
        assertEquals(HOUR, SiteArchivePeriod.startOf(1L, HOUR));
        assertEquals(Duration.ofHours(2), SiteArchivePeriod.endOf(1L, HOUR));
    }

    @Test
    void worksWithAStepThatIsNotAMinuteAndWithOneThatSkipsPeriods() {
        Duration ninetySeconds = Duration.ofSeconds(90);
        // 40 ticks of 90 s make exactly one hour, so tick 40 closes period 0.
        assertEquals(0L, SiteArchivePeriod.indexOf(ninetySeconds.multipliedBy(40), HOUR));
        assertEquals(1L, SiteArchivePeriod.indexOf(ninetySeconds.multipliedBy(41), HOUR));
        // A step longer than a period leaves periods with no tick at all, and none is invented.
        Duration twoHours = Duration.ofHours(2);
        assertEquals(1L, SiteArchivePeriod.indexOf(twoHours.multipliedBy(1), HOUR));
        assertEquals(3L, SiteArchivePeriod.indexOf(twoHours.multipliedBy(2), HOUR));
        // A step that does not divide the period puts each tick where its instant falls.
        Duration seven = Duration.ofMinutes(7);
        assertEquals(0L, SiteArchivePeriod.indexOf(seven.multipliedBy(8), HOUR));
        assertEquals(1L, SiteArchivePeriod.indexOf(seven.multipliedBy(9), HOUR));
    }

    @Test
    void refusesAnInstantThatIsNotAConfirmedTick() {
        assertThrows(IllegalArgumentException.class,
                () -> SiteArchivePeriod.indexOf(Duration.ZERO, HOUR));
        assertThrows(IllegalArgumentException.class,
                () -> SiteArchivePeriod.indexOf(MINUTE.negated(), HOUR));
        assertThrows(IllegalArgumentException.class,
                () -> SiteArchivePeriod.indexOf(MINUTE, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> SiteArchivePeriod.startOf(-1L, HOUR));
    }

    // Paths

    @Test
    void turnsANameIntoASegmentThatCannotLeaveTheArchive() {
        assertEquals("ROOM-01", SiteArchiveLayout.encode("ROOM-01", "roomCode"));
        // Only the leading dot needs escaping: "%2E." is neither "." nor ".." and still
        // decodes back to "..".
        assertEquals("%2E.", SiteArchiveLayout.encode("..", "roomCode"));
        assertEquals("%2E", SiteArchiveLayout.encode(".", "roomCode"));
        assertEquals("%2Ehidden", SiteArchiveLayout.encode(".hidden", "roomCode"));
        assertEquals("a%2Fb", SiteArchiveLayout.encode("a/b", "roomCode"));
        assertEquals("a%5Cb", SiteArchiveLayout.encode("a\\b", "roomCode"));
        assertEquals("a%20b", SiteArchiveLayout.encode("a b", "roomCode"));
        assertEquals("%25", SiteArchiveLayout.encode("%", "roomCode"));
        for (String name : List.of("ROOM-01", "..", ".", "a/b", "a b", "%", "%2F", "sala ñ",
                "room.01", "A%2Fb"))
            assertEquals(name, SiteArchiveLayout.decode(
                    SiteArchiveLayout.encode(name, "roomCode")), name);
        // Injective: two names that differ cannot land on one directory.
        assertNotEquals(SiteArchiveLayout.encode("a/b", "roomCode"),
                SiteArchiveLayout.encode("a%2Fb", "roomCode"));
        assertThrows(IllegalArgumentException.class, () -> SiteArchiveLayout.encode(" ", "roomCode"));
    }

    @Test
    void buildsTheThreeLevelsAndKeepsThemUnderTheRoot() {
        Path root = Path.of("/tmp/archive");
        RoomCode room = new RoomCode("../escape");

        Path unit = SiteArchiveLayout.unitFile(root, "run-1", room, 7L);

        assertTrue(unit.startsWith(root));
        assertEquals("period-000007.csv.gz", unit.getFileName().toString());
        assertEquals("%2E.%2Fescape", unit.getParent().getFileName().toString());
        assertEquals("run-1", unit.getParent().getParent().getFileName().toString());
        assertEquals(7L, SiteArchiveLayout.periodOf("period-000007.csv.gz"));
        assertEquals(-1L, SiteArchiveLayout.periodOf("period-xx.csv.gz"));
        assertEquals(-1L, SiteArchiveLayout.periodOf("period-000007.csv.gz.tmp"));
        assertTrue(SiteArchiveLayout.isTemporary("period-000007.csv.gz.tmp"));
        assertFalse(SiteArchiveLayout.isTemporary("period-000007.csv.gz"));
        assertThrows(IllegalArgumentException.class,
                () -> SiteArchiveLayout.unitFile(root, "run-1", room, -1L));
    }

    // Space

    @Test
    void warnsAboutSpaceWithoutEverDeletingAnything() {
        Path directory = Path.of("/tmp/archive");

        assertTrue(SiteArchiveWriter.spaceWarning(directory, 1_000_000L, 1_000L).isEmpty());
        assertTrue(SiteArchiveWriter.spaceWarning(directory, 10_000L, 1_000L).isEmpty());
        SiteArchiveWarning warning =
                SiteArchiveWriter.spaceWarning(directory, 9_999L, 1_000L).orElseThrow();
        assertEquals(SiteArchiveWarning.Kind.LOW_DISK_SPACE, warning.kind());
        assertFalse(warning.blocksDurability(), "a full disk is news, not a broken promise");
        assertTrue(warning.message().contains("free space"));
        assertTrue(warning.message().contains("never purges"));
        assertEquals(directory.toString(), warning.path().orElseThrow());
        // An absurd unit size must not overflow into a silent pass.
        assertTrue(SiteArchiveWriter.spaceWarning(directory, Long.MAX_VALUE - 1L, Long.MAX_VALUE)
                .isPresent());
    }

    // Policy

    @Test
    void writesNothingAnywhereWhenItIsOff() {
        SiteArchivePolicy off = SiteArchivePolicy.disabled();

        assertFalse(off.enabled());
        assertTrue(off.root().isEmpty());
        assertEquals(SiteArchivePolicy.DEFAULT_PERIOD_LENGTH, off.periodLength());
        assertTrue(SiteArchivePolicy.under(Path.of("/tmp/x")).enabled());
        assertEquals(Duration.ofMinutes(5),
                SiteArchivePolicy.under(Path.of("/tmp/x"), Duration.ofMinutes(5)).periodLength());
        assertThrows(IllegalArgumentException.class,
                () -> SiteArchivePolicy.under(Path.of("/tmp/x"), Duration.ZERO));
        assertThrows(NullPointerException.class, () -> SiteArchivePolicy.under(null));
    }
}
