package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Where a unit lives on disk, and how a name becomes a path segment that cannot escape.
 *
 * <p>The layout keeps the three things D5-D7 asks to keep apart in three levels:
 * {@code <root>/<run>/<room>/period-NNNNNN.csv.gz}. A run never writes into another run's
 * directory, a room never into another room's, and a period is one file.
 *
 * <h2>A name is data, a path is not</h2>
 * <p>A run id and a room code come from a configuration, which means they come from outside. Used
 * as a path segment, {@code ..} would climb out of the archive and {@code a/b} would invent a
 * level. So a segment is <b>encoded</b> rather than trusted: everything outside
 * {@code A-Za-z0-9._-} becomes {@code %XX} over its UTF-8 bytes, {@code %} itself included, and a
 * leading dot is encoded too, which rules out {@code .}, {@code ..} and hidden files in one go.
 *
 * <p>The encoding is injective, so two different codes can never land on the same directory, and
 * it is reversible, so the reader can list the rooms of a run without opening a file. The real
 * code is also written inside every unit, and the reader checks the two agree.
 */
final class SiteArchiveLayout {

    private static final String UNIT_SUFFIX = ".csv.gz";
    private static final String TEMPORARY_SUFFIX = ".csv.gz.tmp";

    private SiteArchiveLayout() {
        throw new AssertionError("SiteArchiveLayout is a path calculator and is not instantiable");
    }

    /**
     * The directory of one run.
     *
     * @param root  where the archive lives
     * @param runId the run
     * @return {@code <root>/<run>}
     */
    static Path runDirectory(Path root, String runId) {
        Objects.requireNonNull(root, "root cannot be null");
        return resolveSafely(root, encode(runId, "runId"));
    }

    /**
     * The directory of one room of one run.
     *
     * @param root  where the archive lives
     * @param runId the run
     * @param room  the room
     * @return {@code <root>/<run>/<room>}
     */
    static Path roomDirectory(Path root, String runId, RoomCode room) {
        Objects.requireNonNull(room, "room cannot be null");
        return resolveSafely(runDirectory(root, runId), encode(room.value(), "roomCode"));
    }

    /**
     * The file of one period of one room of one run.
     *
     * @param root        where the archive lives
     * @param runId       the run
     * @param room        the room
     * @param periodIndex the period
     * @return the published path
     */
    static Path unitFile(Path root, String runId, RoomCode room, long periodIndex) {
        if (periodIndex < 0L)
            throw new IllegalArgumentException("a period index is >= 0: " + periodIndex);
        return resolveSafely(roomDirectory(root, runId, room), unitName(periodIndex));
    }

    /**
     * The file a unit is written to before it is published.
     *
     * @param root        where the archive lives
     * @param runId       the run
     * @param room        the room
     * @param periodIndex the period
     * @return the temporary path, in the same directory and therefore on the same file system
     */
    static Path temporaryFile(Path root, String runId, RoomCode room, long periodIndex) {
        if (periodIndex < 0L)
            throw new IllegalArgumentException("a period index is >= 0: " + periodIndex);
        return resolveSafely(roomDirectory(root, runId, room),
                String.format("period-%06d%s", periodIndex, TEMPORARY_SUFFIX));
    }

    /**
     * @param periodIndex the period
     * @return the file name of its unit
     */
    static String unitName(long periodIndex) {
        return String.format("period-%06d%s", periodIndex, UNIT_SUFFIX);
    }

    /**
     * The period a published file name names.
     *
     * @param fileName the name
     * @return its period index, or {@code -1} when the name is not a unit's
     */
    static long periodOf(String fileName) {
        Objects.requireNonNull(fileName, "fileName cannot be null");
        if (!fileName.startsWith("period-") || !fileName.endsWith(UNIT_SUFFIX)) return -1L;
        String digits = fileName.substring("period-".length(),
                fileName.length() - UNIT_SUFFIX.length());
        if (digits.isEmpty()) return -1L;
        for (int index = 0; index < digits.length(); index++)
            if (digits.charAt(index) < '0' || digits.charAt(index) > '9') return -1L;
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException tooLong) {
            return -1L;
        }
    }

    /**
     * @param fileName the name
     * @return whether it is a unit that was never published
     */
    static boolean isTemporary(String fileName) {
        Objects.requireNonNull(fileName, "fileName cannot be null");
        return fileName.startsWith("period-") && fileName.endsWith(TEMPORARY_SUFFIX);
    }

    /**
     * Turns a name into a path segment that is only ever a name.
     *
     * @param value what to encode
     * @param what  the name of the thing, for the message of a refusal
     * @return the segment
     * @throws IllegalArgumentException if the value is blank
     */
    static String encode(String value, String what) {
        Objects.requireNonNull(value, what + " cannot be null");
        if (value.isBlank()) throw new IllegalArgumentException(what + " cannot be blank");
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder segment = new StringBuilder(bytes.length);
        for (int index = 0; index < bytes.length; index++) {
            int octet = bytes[index] & 0xFF;
            boolean plain = (octet >= 'A' && octet <= 'Z') || (octet >= 'a' && octet <= 'z')
                    || (octet >= '0' && octet <= '9') || octet == '_' || octet == '-'
                    || (octet == '.' && index > 0);
            if (plain) segment.append((char) octet);
            else segment.append('%').append(String.format("%02X", octet));
        }
        return segment.toString();
    }

    /**
     * Turns a path segment back into the name it encodes.
     *
     * @param segment the segment
     * @return the name
     * @throws IllegalArgumentException if the segment is not one this layout wrote
     */
    static String decode(String segment) {
        Objects.requireNonNull(segment, "segment cannot be null");
        byte[] bytes = new byte[segment.length()];
        int length = 0;
        int index = 0;
        while (index < segment.length()) {
            char character = segment.charAt(index);
            if (character != '%') {
                bytes[length++] = (byte) character;
                index++;
                continue;
            }
            if (index + 2 >= segment.length())
                throw new IllegalArgumentException("a truncated escape in '" + segment + "'");
            int octet;
            try {
                octet = Integer.parseInt(segment.substring(index + 1, index + 3), 16);
            } catch (NumberFormatException malformed) {
                throw new IllegalArgumentException("a malformed escape in '" + segment + "'",
                        malformed);
            }
            bytes[length++] = (byte) octet;
            index += 3;
        }
        return new String(bytes, 0, length, StandardCharsets.UTF_8);
    }

    private static Path resolveSafely(Path parent, String segment) {
        Path resolved = parent.resolve(segment).normalize();
        if (!resolved.startsWith(parent.normalize()))
            throw new IllegalArgumentException("'" + segment + "' would leave " + parent);
        return resolved;
    }
}
