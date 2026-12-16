package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Resolves the noise seed every room of a site simulates with.
 *
 * <p>A site carries one global seed. A room either declares its own seed, which is then used literally,
 * or receives one derived from the global seed and from its own code. The traditional single-room paths
 * are untouched: they keep passing their seed directly, as the companion UI does with {@code 1234L}.
 *
 * <h2>Derivation</h2>
 * <p>Without an explicit value, the seed is the SHA-256 digest of the eight big-endian bytes of the
 * global seed followed, with no separator, by the UTF-8 bytes of {@link RoomCode#value()}; the first
 * eight bytes of that digest are read as a signed big-endian {@code long}. For the global seed
 * {@code 1234L} and the code {@code "Aa"} this yields {@code -6010015095102265170L}.
 *
 * <p>The derivation reads nothing else. It does not use {@link Object#hashCode()}, a random seed, the
 * clock, or a sequential draw from a shared generator, so the result is stable across runs and JVMs and
 * is independent of the declaration order, of the number of rooms, of the room name and of what any
 * other room was given. Adding a second room therefore never changes the first one. The room code is
 * taken exactly as declared, so case and admitted whitespace matter: {@code "Aa"} and {@code "BB"},
 * which share a Java {@code hashCode}, derive different seeds.
 *
 * <p>Every {@code long} is a valid seed, zero included, both as a global seed and as an override. Two
 * rooms may deliberately share one to reproduce the same inputs on independent objects.
 *
 * <p>Instances are immutable: the override map is copied defensively, so later changes to the supplied
 * map never reach the policy. Validating overrides against the rooms a site actually declares belongs to
 * the assembly step that knows them all, not here.
 *
 * @author CPZ
 */
final class RoomSeedPolicy {

    private final long globalSeed;
    private final Map<RoomCode, Long> overridesByRoom;

    private RoomSeedPolicy(long globalSeed, Map<RoomCode, Long> overridesByRoom) {
        this.globalSeed = globalSeed;
        this.overridesByRoom = overridesByRoom;
    }

    /**
     * Creates a policy that derives every seed from the global one.
     *
     * @param globalSeed seed of the site; any {@code long} is valid
     * @return a policy with no override
     */
    static RoomSeedPolicy of(long globalSeed) {
        return new RoomSeedPolicy(globalSeed, Map.of());
    }

    /**
     * Creates a policy with explicit seeds for some rooms.
     *
     * @param globalSeed seed of the site; any {@code long} is valid
     * @param overridesByRoom seeds declared per room, copied defensively
     * @return a policy that prefers an override and derives the rest
     *
     * @throws NullPointerException if the map is {@code null} or holds a {@code null} key or value
     */
    static RoomSeedPolicy of(long globalSeed, Map<RoomCode, Long> overridesByRoom) {
        Objects.requireNonNull(overridesByRoom, "overridesByRoom cannot be null");
        Map<RoomCode, Long> copy = new HashMap<>();
        for (Map.Entry<RoomCode, Long> entry : overridesByRoom.entrySet()) {
            Objects.requireNonNull(entry.getKey(), "overridesByRoom cannot contain a null room code");
            Objects.requireNonNull(entry.getValue(), "overridesByRoom cannot contain a null seed");
            copy.put(entry.getKey(), entry.getValue());
        }
        return new RoomSeedPolicy(globalSeed, Map.copyOf(copy));
    }

    /**
     * Returns the seed a room simulates with.
     *
     * @param room room to resolve
     * @return its declared seed when it has one, otherwise the derived seed
     *
     * @throws NullPointerException if {@code room} is {@code null}
     */
    long seedFor(RoomCode room) {
        Objects.requireNonNull(room, "room cannot be null");
        Long declared = overridesByRoom.get(room);
        return declared != null ? declared : derive(globalSeed, room.value());
    }

    /**
     * Requires every declared override to name a room the site actually declares.
     *
     * <p>Checking the keys needs the whole site, so it belongs to the step that knows every room, not to
     * this policy's construction. This method performs that check without exposing the override map: it
     * only reports the codes that match no room. A site of a single room is checked like any other.</p>
     *
     * @param declaredRooms codes of the rooms the site declares
     *
     * @throws NullPointerException if {@code declaredRooms} is {@code null}
     * @throws IllegalArgumentException if an override names a room the site does not declare, listing
     *         the unknown codes in a deterministic order
     */
    void requireOverridesWithin(Set<RoomCode> declaredRooms) {
        Objects.requireNonNull(declaredRooms, "declaredRooms cannot be null");
        List<String> unknown = overridesByRoom.keySet().stream()
                .filter(room -> !declaredRooms.contains(room))
                .map(RoomCode::value)
                .sorted()
                .toList();
        if (unknown.isEmpty()) return;
        throw new IllegalArgumentException(
                "seed overrides name rooms the site does not declare: " + String.join(", ", unknown));
    }

    /**
     * Returns the global seed of the site.
     *
     * @return the seed every non-overridden room derives from
     */
    long globalSeed() {
        return globalSeed;
    }

    /**
     * Derives a room seed from a global seed and a room code.
     *
     * @param globalSeed seed of the site
     * @param roomCode code of the room, used exactly as declared
     * @return the first eight digest bytes read as a signed big-endian {@code long}
     */
    static long derive(long globalSeed, String roomCode) {
        Objects.requireNonNull(roomCode, "roomCode cannot be null");
        byte[] code = roomCode.getBytes(StandardCharsets.UTF_8);
        ByteBuffer input = ByteBuffer.allocate(Long.BYTES + code.length);
        input.putLong(globalSeed).put(code);
        byte[] digest = sha256().digest(input.array());
        return ByteBuffer.wrap(digest, 0, Long.BYTES).getLong();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required to derive room seeds", exception);
        }
    }
}
