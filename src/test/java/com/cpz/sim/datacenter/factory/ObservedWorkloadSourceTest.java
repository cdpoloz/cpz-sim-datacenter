package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.workload.WorkloadSource;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The observed source reports by value and otherwise changes nothing.
 *
 * @author CPZ
 */
class ObservedWorkloadSourceTest {

    private static final Path COMPOSITION =
            Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final RoomCode ROOM = new RoomCode("ROOM-01");
    private static final long SEED = 1234L;

    /** A controlled reference: known samples, and a record of exactly what it was asked. */
    private static final class ReferenceWorkloadSource implements WorkloadSource {
        private final List<Server> servers = new ArrayList<>();
        private final List<SimulationTick> ticks = new ArrayList<>();
        private int resets;
        private double next = 0.1;

        @Override
        public double getUtilization(Server server, SimulationTick tick) {
            servers.add(server);
            ticks.add(tick);
            next += 0.1;
            return next;
        }

        @Override
        public void reset() {
            resets++;
        }

        int calls() {
            return ticks.size();
        }
    }

    /** What the observer was told, by value. */
    private record Report(RoomCode room, SimulationTick tick) {
    }

    private static DatacenterDefinition definition() {
        return new JsonDatacenterConfigLoader().load(COMPOSITION);
    }

    private static Server anyServer() {
        return new DatacenterFactory().create(definition()).getServers().getFirst();
    }

    private static SimulationTick tick(long index) {
        return new SimulationTick(index, STEP.multipliedBy(index), STEP);
    }

    // 1. The samples are the real ones

    @Test
    void shouldReturnTheDelegateValueAndAskItExactlyOncePerRead() {
        ReferenceWorkloadSource reference = new ReferenceWorkloadSource();
        ReferenceWorkloadSource control = new ReferenceWorkloadSource();
        List<Report> reports = new ArrayList<>();
        ObservedWorkloadSource observed =
                new ObservedWorkloadSource(ROOM, reference, (room, tick) -> reports.add(new Report(room, tick)));
        Server server = anyServer();

        for (long index = 1; index <= 4; index++) {
            double expected = control.getUtilization(server, tick(index));
            assertEquals(expected, observed.getUtilization(server, tick(index)), "tick " + index);
        }

        assertEquals(4, reference.calls(), "exactly one delegation per read, never zero and never two");
        assertEquals(control.calls(), reference.calls(), "the reference and the wrapped source agree");
        assertEquals(List.of(tick(1), tick(2), tick(3), tick(4)), reports.stream().map(Report::tick).toList());
        assertEquals(List.of(ROOM, ROOM, ROOM, ROOM), reports.stream().map(Report::room).toList());
    }

    @Test
    void shouldHandTheServerToTheDelegateAndOnlyValuesToTheObserver() {
        ReferenceWorkloadSource reference = new ReferenceWorkloadSource();
        List<Report> reports = new ArrayList<>();
        ObservedWorkloadSource observed =
                new ObservedWorkloadSource(ROOM, reference, (room, tick) -> reports.add(new Report(room, tick)));
        Server server = anyServer();

        observed.getUtilization(server, tick(1));

        assertSame(server, reference.servers.getFirst(), "the real source is fed the live server");
        // The observer signature carries no server at all: what it got are two immutable values.
        assertEquals(1, reports.size());
        assertEquals(ROOM, reports.getFirst().room());
        assertEquals(tick(1), reports.getFirst().tick());
    }

    @Test
    void shouldForwardResetWithoutReportingIt() {
        ReferenceWorkloadSource reference = new ReferenceWorkloadSource();
        List<Report> reports = new ArrayList<>();
        ObservedWorkloadSource observed =
                new ObservedWorkloadSource(ROOM, reference, (room, tick) -> reports.add(new Report(room, tick)));

        observed.reset();

        assertEquals(1, reference.resets, "the reset reaches the real source");
        assertEquals(List.of(), reports, "a reset is not a read");
    }

    // 2. Failures and arguments

    @Test
    void shouldPropagateTheObserverFailureWithoutAskingTheDelegate() {
        IllegalStateException expected = new IllegalStateException("workload feed lost");
        ReferenceWorkloadSource reference = new ReferenceWorkloadSource();
        ObservedWorkloadSource observed = new ObservedWorkloadSource(ROOM, reference, (room, tick) -> {
            throw expected;
        });

        IllegalStateException failure =
                assertThrows(IllegalStateException.class, () -> observed.getUtilization(anyServer(), tick(1)));

        assertSame(expected, failure, "the very instance, neither copied nor wrapped");
        assertEquals(0, reference.calls(), "the observer is notified before the real source is asked");
    }

    @Test
    void shouldRejectNullArguments() {
        WorkloadSource source = new ReferenceWorkloadSource();
        WorkloadReadObserver observer = (room, tick) -> { };
        assertThrows(NullPointerException.class, () -> new ObservedWorkloadSource(null, source, observer));
        assertThrows(NullPointerException.class, () -> new ObservedWorkloadSource(ROOM, null, observer));
        assertThrows(NullPointerException.class, () -> new ObservedWorkloadSource(ROOM, source, null));
    }

    // 3. A whole room reads the same under observation

    @Test
    void shouldLetAnObservedRoomRunExactlyLikeAnUnobservedOne() {
        DatacenterDefinition definition = definition();
        RoomScopedDatacenterDefinition room = new RoomScopedDatacenterDefinition(definition);
        List<Report> reports = new ArrayList<>();

        RoomSimulationSession plain = session(room, null);
        RoomSimulationSession watched = session(room, (code, tick) -> reports.add(new Report(code, tick)));

        for (int i = 0; i < 3; i++) {
            assertEquals(plain.step(), watched.step(), "the ticks agree");
            assertEquals(outcome(plain), outcome(watched), "observation changes no sample");
        }
        assertTrue(reports.size() >= 3 * definition.servers().size(), "the reads really were observed");
        assertEquals(List.of(ROOM), reports.stream().map(Report::room).distinct().toList());
    }

    /** A session over its own model and its own real sources, optionally observed. */
    private static RoomSimulationSession session(
            RoomScopedDatacenterDefinition room,
            WorkloadReadObserver observer
    ) {
        Datacenter model = new DatacenterFactory().create(room.definition());
        RoomInputSources sources = new RoomInputSourceFactory().create(room, model, SEED);
        WorkloadSource workload = observer == null
                ? sources.workloadSource()
                : new ObservedWorkloadSource(room.roomCode(), sources.workloadSource(), observer);
        return new RoomSimulationSession(room, model, STEP, workload, sources.serverPowerInputSource());
    }

    /** Representative observable outcome of one room. */
    private static List<Double> outcome(RoomSimulationSession session) {
        List<Double> values = new ArrayList<>();
        values.add((double) session.datacenter().getTotalItPowerWatts());
        values.add(session.composition().energySystem().getConsumedEnergyWh());
        for (Server server : session.datacenter().getServers()) {
            values.add(server.getUtilization());
            values.add((double) server.getCurrentPowerWatts());
            values.add(session.composition().temperatureSystem()
                    .getThermalStateAt(server.getLocation()).getTemperatureCelsius());
        }
        return values;
    }
}
