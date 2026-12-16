package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * @author CPZ
 */
class RoomSeedPolicyTest {

    private static final RoomCode ROOM_A = new RoomCode("ROOM-A");
    private static final RoomCode ROOM_B = new RoomCode("ROOM-B");

    // 1. Derivation vector and sensitivity

    @Test
    void shouldReproduceTheDocumentedDerivationVector() {
        assertEquals(-6010015095102265170L, RoomSeedPolicy.derive(1234L, "Aa"));
        assertEquals(-6010015095102265170L, RoomSeedPolicy.of(1234L).seedFor(new RoomCode("Aa")));
    }

    @Test
    void shouldDistinguishCodesThatShareAJavaHashCode() {
        assertEquals("Aa".hashCode(), "BB".hashCode(), "the fixture must keep the hashCode collision");
        assertNotEquals(RoomSeedPolicy.derive(1234L, "Aa"), RoomSeedPolicy.derive(1234L, "BB"));
    }

    @Test
    void shouldDependOnTheGlobalSeed() {
        assertNotEquals(RoomSeedPolicy.derive(1234L, "ROOM-A"), RoomSeedPolicy.derive(1235L, "ROOM-A"));
        assertNotEquals(RoomSeedPolicy.derive(0L, "ROOM-A"), RoomSeedPolicy.derive(1L, "ROOM-A"));
    }

    @Test
    void shouldDependOnTheExactRoomCode() {
        assertNotEquals(RoomSeedPolicy.derive(1234L, "ROOM-A"), RoomSeedPolicy.derive(1234L, "room-a"));
        assertNotEquals(RoomSeedPolicy.derive(1234L, "ROOM-A"), RoomSeedPolicy.derive(1234L, " ROOM-A"));
        assertNotEquals(RoomSeedPolicy.derive(1234L, "ROOM-A"), RoomSeedPolicy.derive(1234L, "ROOM-A "));
    }

    @Test
    void shouldBeStableAcrossInstancesAndCalls() {
        long first = RoomSeedPolicy.of(1234L).seedFor(ROOM_A);
        long second = RoomSeedPolicy.of(1234L).seedFor(new RoomCode("ROOM-A"));
        assertEquals(first, second);
        assertEquals(first, RoomSeedPolicy.of(1234L).seedFor(ROOM_A));
    }

    @ParameterizedTest
    @ValueSource(longs = {Long.MIN_VALUE, -1L, 0L, 1L, 1234L, Long.MAX_VALUE})
    void shouldAcceptTheWholeLongRangeAsGlobalSeed(long globalSeed) {
        assertEquals(RoomSeedPolicy.derive(globalSeed, "ROOM-A"), RoomSeedPolicy.of(globalSeed).seedFor(ROOM_A));
    }

    @ParameterizedTest
    @ValueSource(longs = {Long.MIN_VALUE, -1L, 0L, 1L, Long.MAX_VALUE})
    void shouldUseAnOverrideLiterally(long override) {
        assertEquals(override, RoomSeedPolicy.of(1234L, Map.of(ROOM_A, override)).seedFor(ROOM_A));
    }

    // Precedence and independence

    @Test
    void shouldPreferTheOverrideOverTheDerivedSeed() {
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L, Map.of(ROOM_A, 99L));
        assertEquals(99L, policy.seedFor(ROOM_A));
        assertEquals(RoomSeedPolicy.derive(1234L, "ROOM-B"), policy.seedFor(ROOM_B));
    }

    @Test
    void shouldKeepTheOverrideWhenTheGlobalSeedChanges() {
        assertEquals(99L, RoomSeedPolicy.of(1234L, Map.of(ROOM_A, 99L)).seedFor(ROOM_A));
        assertEquals(99L, RoomSeedPolicy.of(4321L, Map.of(ROOM_A, 99L)).seedFor(ROOM_A));
    }

    @Test
    void shouldNotLetOneRoomAffectAnother() {
        long derivedB = RoomSeedPolicy.of(1234L).seedFor(ROOM_B);
        assertEquals(derivedB, RoomSeedPolicy.of(1234L, Map.of(ROOM_A, 7L)).seedFor(ROOM_B));
        assertEquals(derivedB, RoomSeedPolicy.of(1234L, Map.of(ROOM_A, 8L)).seedFor(ROOM_B));
        assertEquals(derivedB,
                RoomSeedPolicy.of(1234L, Map.of(ROOM_A, 8L, new RoomCode("ROOM-C"), 9L)).seedFor(ROOM_B));
    }

    @Test
    void shouldAllowTwoRoomsToShareASeedDeliberately() {
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L, Map.of(ROOM_A, 42L, ROOM_B, 42L));
        assertEquals(42L, policy.seedFor(ROOM_A));
        assertEquals(42L, policy.seedFor(ROOM_B));
    }

    // Defensive copy and nulls

    @Test
    void shouldCopyTheOverrideMapDefensively() {
        Map<RoomCode, Long> supplied = new HashMap<>();
        supplied.put(ROOM_A, 99L);
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L, supplied);

        supplied.put(ROOM_A, 1_000L);
        supplied.put(ROOM_B, 2_000L);
        supplied.clear();

        assertEquals(99L, policy.seedFor(ROOM_A));
        assertEquals(RoomSeedPolicy.derive(1234L, "ROOM-B"), policy.seedFor(ROOM_B));
    }

    @Test
    void shouldRejectNullArguments() {
        assertThrows(NullPointerException.class, () -> RoomSeedPolicy.of(1234L, null));
        assertThrows(NullPointerException.class, () -> RoomSeedPolicy.of(1234L).seedFor(null));
        assertThrows(NullPointerException.class, () -> RoomSeedPolicy.derive(1234L, null));

        Map<RoomCode, Long> nullValue = new HashMap<>();
        nullValue.put(ROOM_A, null);
        assertThrows(NullPointerException.class, () -> RoomSeedPolicy.of(1234L, nullValue));

        Map<RoomCode, Long> nullKey = new HashMap<>();
        nullKey.put(null, 1L);
        assertThrows(NullPointerException.class, () -> RoomSeedPolicy.of(1234L, nullKey));
    }

    @Test
    void shouldExposeTheGlobalSeed() {
        assertEquals(1234L, RoomSeedPolicy.of(1234L).globalSeed());
        assertEquals(0L, RoomSeedPolicy.of(0L, Map.of(ROOM_A, 5L)).globalSeed());
    }
}
